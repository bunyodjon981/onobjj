package com.example.data.remote

import android.util.Base64
import android.util.Base64OutputStream
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import retrofit2.Retrofit
import retrofit2.converter.moshi.MoshiConverterFactory
import java.io.File
import java.io.FileInputStream
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

object GitHubClientFactory {

    private const val GITHUB_API_BASE_URL = "https://api.github.com/"
    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    private val OCTET_STREAM_MEDIA_TYPE = "application/octet-stream".toMediaType()

    private val moshi: Moshi by lazy {
        Moshi.Builder()
            .addLast(KotlinJsonAdapterFactory())
            .build()
    }

    fun createApiService(token: String): GitHubApiService {
        val authInterceptor = Interceptor { chain ->
            val request = chain.request().newBuilder()
                .header("Authorization", "Bearer ${token.trim()}")
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2022-11-28")
                .header("User-Agent", "GitAPK-Android-Builder/2.0")
                .build()
            chain.proceed(request)
        }

        val okHttpClient = OkHttpClient.Builder()
            .addInterceptor(authInterceptor)
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .writeTimeout(180, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()

        return Retrofit.Builder()
            .baseUrl(GITHUB_API_BASE_URL)
            .client(okHttpClient)
            .addConverterFactory(MoshiConverterFactory.create(moshi))
            .build()
            .create(GitHubApiService::class.java)
    }

    /**
     * Streams a disk file directly as a Git Blob JSON body {"encoding":"base64","content":"..."}
     * using only a ~16 KB buffer — prevents OutOfMemoryError on large projects/ZIPs.
     */
    fun createStreamingBlobRequestBody(file: File): RequestBody {
        val fileLength = file.length()
        val encodedLength = ((fileLength + 2L) / 3L) * 4L
        val prefix = "{\"encoding\":\"base64\",\"content\":\"".toByteArray(Charsets.UTF_8)
        val suffix = "\"}".toByteArray(Charsets.UTF_8)

        return object : RequestBody() {
            override fun contentType(): MediaType = JSON_MEDIA_TYPE

            override fun contentLength(): Long = prefix.size + encodedLength + suffix.size

            override fun writeTo(sink: BufferedSink) {
                sink.write(prefix)
                val b64Out = Base64OutputStream(
                    object : java.io.OutputStream() {
                        override fun write(b: Int) {
                            sink.writeByte(b)
                        }

                        override fun write(b: ByteArray, off: Int, len: Int) {
                            sink.write(b, off, len)
                        }
                    },
                    Base64.NO_WRAP or Base64.NO_CLOSE
                )
                FileInputStream(file).use { fis ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        val read = fis.read(buffer)
                        if (read == -1) break
                        b64Out.write(buffer, 0, read)
                    }
                    b64Out.flush()
                    b64Out.close()
                }
                sink.write(suffix)
            }
        }
    }

    /**
     * Uploads a raw file (or a byte slice of a multi-GB file) directly from disk to a
     * GitHub Release asset URL without Base64 expansion or RAM buffering.
     */
    fun uploadReleaseAssetStreaming(
        uploadUrlTemplate: String,
        assetName: String,
        token: String,
        sourceFile: File,
        offset: Long = 0L,
        length: Long = sourceFile.length() - offset,
        onProgress: (bytesSent: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ) {
        val baseUploadUrl = uploadUrlTemplate.substringBefore('{')
        val encodedName = URLEncoder.encode(assetName, "UTF-8").replace("+", "%20")
        val targetUrl = "$baseUploadUrl?name=$encodedName"

        val client = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(300, TimeUnit.SECONDS)
            .writeTimeout(0, TimeUnit.SECONDS) // allow multi-GB streaming uploads
            .retryOnConnectionFailure(true)
            .build()

        val streamingBody = object : RequestBody() {
            override fun contentType(): MediaType = OCTET_STREAM_MEDIA_TYPE

            override fun contentLength(): Long = length

            override fun writeTo(sink: BufferedSink) {
                FileInputStream(sourceFile).use { fis ->
                    var skipped = 0L
                    while (skipped < offset) {
                        val step = fis.skip(offset - skipped)
                        if (step <= 0L) break
                        skipped += step
                    }
                    val buffer = ByteArray(32 * 1024)
                    var remaining = length
                    var sent = 0L
                    var lastReport = 0L
                    while (remaining > 0L) {
                        val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                        val read = fis.read(buffer, 0, toRead)
                        if (read == -1) break
                        sink.write(buffer, 0, read)
                        remaining -= read
                        sent += read
                        val now = System.currentTimeMillis()
                        if (sent == length || now - lastReport >= 350L) {
                            lastReport = now
                            onProgress(sent, length)
                        }
                    }
                }
            }
        }

        val request = Request.Builder()
            .url(targetUrl)
            .post(streamingBody)
            .header("Authorization", "Bearer ${token.trim()}")
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .header("User-Agent", "GitAPK-Android-Builder/2.0")
            .build()

        client.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) {
                val errBody = resp.body?.string()?.take(240).orEmpty()
                error("Release asset yuklashda HTTP ${resp.code}: $errBody")
            }
        }
    }

    /**
     * Downloads an artifact ZIP from GitHub's archive_download_url.
     * Handles the 302 redirect cleanly without forwarding the GitHub Authorization
     * header to Azure Blob Storage signed URLs.
     */
    fun downloadArtifactZip(
        archiveDownloadUrl: String,
        token: String,
        destinationZipFile: File,
        onProgress: (bytesRead: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ) {
        val noRedirectClient = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(180, TimeUnit.SECONDS)
            .build()

        val initialRequest = Request.Builder()
            .url(archiveDownloadUrl)
            .header("Authorization", "Bearer ${token.trim()}")
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .header("User-Agent", "GitAPK-Android-Builder/2.0")
            .build()

        val downloadTargetUrl: String = noRedirectClient.newCall(initialRequest).execute().use { resp ->
            when (resp.code) {
                in 300..399 -> {
                    resp.header("Location")
                        ?: error("GitHub artifact yo'naltirish manzili topilmadi")
                }
                in 200..299 -> {
                    writeResponseBodyToFile(resp.body, destinationZipFile, onProgress)
                    return
                }
                else -> error("Artifact yuklab olishda HTTP ${resp.code} xatosi")
            }
        }

        val cleanDownloadClient = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(300, TimeUnit.SECONDS)
            .build()

        val redirectRequest = Request.Builder()
            .url(downloadTargetUrl)
            .build()

        cleanDownloadClient.newCall(redirectRequest).execute().use { resp ->
            if (!resp.isSuccessful) {
                error("Artifact faylni yuklashda HTTP ${resp.code} xatosi")
            }
            writeResponseBodyToFile(resp.body, destinationZipFile, onProgress)
        }
    }

    private fun writeResponseBodyToFile(
        body: okhttp3.ResponseBody?,
        destination: File,
        onProgress: (Long, Long) -> Unit
    ) {
        val responseBody = body ?: error("Bo'sh artifact javobi")
        val contentLength = responseBody.contentLength()
        destination.parentFile?.mkdirs()

        responseBody.byteStream().use { input ->
            destination.outputStream().use { output ->
                val buffer = ByteArray(32 * 1024)
                var totalRead = 0L
                var lastReport = 0L
                while (true) {
                    val read = input.read(buffer)
                    if (read == -1) break
                    output.write(buffer, 0, read)
                    totalRead += read
                    val now = System.currentTimeMillis()
                    if (totalRead == contentLength || now - lastReport >= 300L) {
                        lastReport = now
                        onProgress(totalRead, contentLength)
                    }
                }
            }
        }
    }
}
