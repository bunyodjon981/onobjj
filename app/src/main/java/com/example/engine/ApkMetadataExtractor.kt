package com.example.engine

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import java.io.File

data class ApkMetadata(
    val appName: String,
    val packageName: String,
    val iconPath: String
)

object ApkMetadataExtractor {

    fun extract(
        context: Context,
        apkFile: File,
        fallbackName: String,
        iconOutputDir: File
    ): ApkMetadata {
        return runCatching {
            val pm = context.packageManager
            val archiveInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageArchiveInfo(
                    apkFile.absolutePath,
                    PackageManager.PackageInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageArchiveInfo(apkFile.absolutePath, 0)
            }

            val appInfo = archiveInfo?.applicationInfo
            if (appInfo == null) {
                return ApkMetadata(
                    appName = fallbackName,
                    packageName = "",
                    iconPath = ""
                )
            }

            appInfo.sourceDir = apkFile.absolutePath
            appInfo.publicSourceDir = apkFile.absolutePath

            val resolvedLabel = runCatching {
                pm.getApplicationLabel(appInfo).toString().trim()
            }.getOrDefault("").ifBlank { fallbackName }

            val resolvedPackage = archiveInfo.packageName.orEmpty()

            val iconPath = runCatching {
                val drawable = pm.getApplicationIcon(appInfo)
                saveDrawableAsPng(drawable, iconOutputDir, "${apkFile.nameWithoutExtension}.png")
            }.getOrDefault("")

            ApkMetadata(
                appName = resolvedLabel,
                packageName = resolvedPackage,
                iconPath = iconPath
            )
        }.getOrElse {
            ApkMetadata(
                appName = fallbackName,
                packageName = "",
                iconPath = ""
            )
        }
    }

    private fun saveDrawableAsPng(drawable: Drawable, dir: File, fileName: String): String {
        dir.mkdirs()
        val outFile = File(dir, fileName)
        val bitmap = if (drawable is BitmapDrawable && drawable.bitmap != null) {
            drawable.bitmap
        } else {
            val size = 192
            val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            drawable.setBounds(0, 0, canvas.width, canvas.height)
            drawable.draw(canvas)
            bmp
        }
        outFile.outputStream().use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 95, out)
        }
        return outFile.absolutePath
    }
}
