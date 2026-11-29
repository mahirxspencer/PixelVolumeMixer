package com.mahirxspencer.pixelvolumemixer

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class InstalledAppsRepository(context: Context) {

    private val packageManager: PackageManager = context.packageManager
    private val selfPackageName: String = context.packageName

    suspend fun getLaunchableApps(): List<InstalledAppInfo> = withContext(Dispatchers.IO) {
        val launcherIntent = Intent(Intent.ACTION_MAIN, null).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }

        val resolveInfos = try {
            packageManager.queryIntentActivities(launcherIntent, 0)
        } catch (_: Throwable) {
            emptyList()
        }

        val seenPackages = HashSet<String>()
        val result = mutableListOf<InstalledAppInfo>()

        for (resolveInfo in resolveInfos) {
            val pkg = resolveInfo.activityInfo?.packageName ?: continue
            if (pkg == selfPackageName) continue
            if (!seenPackages.add(pkg)) continue

            val label = try {
                resolveInfo.loadLabel(packageManager).toString()
            } catch (_: Throwable) {
                pkg
            }

            val icon = try {
                resolveInfo.loadIcon(packageManager)
            } catch (_: Throwable) {
                null
            }

            result.add(
                InstalledAppInfo(
                    packageName = pkg,
                    appName = label,
                    icon = icon,
                )
            )
        }

        result.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.appName })
    }
}
