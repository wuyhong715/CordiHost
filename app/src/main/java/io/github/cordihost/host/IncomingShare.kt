package io.github.cordihost.host

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Process
import androidx.core.content.IntentCompat

/** No nested intent, path, component or persistent permission is accepted.
 * Do not query an external provider until the user has confirmed the import. */
internal data class IncomingShare(val documents: List<Uri>, val text: String?) {
    companion object {
        fun parse(context: Context, intent: Intent?): IncomingShare? = runCatching {
            if (intent == null || intent.action !in setOf(Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE)) {
                return null
            }
            val documents = LinkedHashSet<Uri>()
            if (intent.action == Intent.ACTION_SEND) {
                IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)?.let(documents::add)
            } else {
                IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                    ?.let { documents.addAll(it) }
            }
            intent.clipData?.let { clip ->
                for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let(documents::add)
            }
            if (documents.isNotEmpty()) {
                val read = Intent.FLAG_GRANT_READ_URI_PERMISSION
                if (intent.flags and read == 0 || documents.any { uri ->
                        uri.scheme != "content" || uri.authority.isNullOrBlank() || uri.authority!!.contains('@') ||
                            uri.authority!!.startsWith(context.packageName + ".") ||
                            context.checkUriPermission(uri, Process.myPid(), Process.myUid(), read) != PackageManager.PERMISSION_GRANTED
                    }) return null
                return IncomingShare(documents.toList(), null)
            }
            val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
            if (text.isNullOrBlank() || text.length > 256 * 1024) return null
            IncomingShare(emptyList(), text)
        }.getOrNull()
    }
}
