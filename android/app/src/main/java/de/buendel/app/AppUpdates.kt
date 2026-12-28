package de.buendel.app

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import de.buendel.core.Updates
import java.io.File

/** Neue Fassungen liegen auf dem CDN. Installieren kann sie nur Android selbst, nach einer Rückfrage. */
class AppUpdates(private val context: Context) : Updates {
    private val installed = context.packageManager.getPackageInfo(context.packageName, 0)
    override val code = installed.longVersionCode
    override val version = installed.versionName ?: ""
    override val url = "https://cdn.mcaffen.de/buendel.php"

    /** Öffnet auf dem CDN nur diese eine Datei. Der normale Schlüssel des CDN gehört nicht in die App. */
    override val key = "d8d0e300a93bb4ada898d061d33d57c0"

    override fun install(file: File) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.update", file)
        context.startActivity(
            Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }
}
