// SPDX-License-Identifier: Apache-2.0
package linuxcontainer.terminal

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import android.text.format.Formatter
import android.util.Log
import android.view.View
import android.view.WindowInsets
import android.widget.ArrayAdapter
import android.widget.AutoCompleteTextView
import android.widget.EditText
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.snackbar.Snackbar
import com.google.android.material.textfield.TextInputLayout
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * A new container from an image of linuxcontainers.org: its distribution,
 * release, name and size. The creation runs in SessionService (its progress
 * in the list of the containers and in a notification).
 */
class NewContainerActivity : AppCompatActivity() {
    private var sessions: SessionService? = null
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            sessions = (binder as SessionService.LocalBinder).getService()
        }

        override fun onServiceDisconnected(name: ComponentName) {
            sessions = null
        }
    }
    private var chosen: LxcImages.Image? = null
    private var sizeJob: Job? = null
    private var existing: Set<String> = emptySet()
    private var ready = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.new_container_activity)
        findViewById<View>(R.id.new_root).setOnApplyWindowInsetsListener { v, insets ->
            val i = insets.getInsets(WindowInsets.Type.systemBars() or
                    WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
            v.setPadding(i.left, i.top, i.right, i.bottom)
            WindowInsets.CONSUMED
        }
        val toolbar = findViewById<MaterialToolbar>(R.id.toolbar)
        toolbar.setNavigationOnClickListener { finish() }
        toolbar.inflateMenu(R.menu.new_container)
        toolbar.setOnMenuItemClickListener {
            create()
            true
        }
        findViewById<EditText>(R.id.size).setText(DEFAULT_SIZE_GB.toString())
        bindService(Intent(this, SessionService::class.java), connection, Context.BIND_AUTO_CREATE)
        lifecycleScope.launch { load() }
    }

    override fun onDestroy() {
        unbindService(connection)
        super.onDestroy()
    }

    /* The images of the server, by distribution, the distributions by the name people know */
    private suspend fun load() {
        val distributions = findViewById<AutoCompleteTextView>(R.id.distribution)
        val versions = findViewById<AutoCompleteTextView>(R.id.version)
        try {
            val byDistribution = withContext(Dispatchers.IO) {
                existing = ContainerService.get()?.listContainers()?.toSet() ?: emptySet()
                LxcImages.list().groupBy { it.distribution }
                    .toSortedMap(compareBy(String.CASE_INSENSITIVE_ORDER) { Distributions.name(it) })
            }
            val ids = byDistribution.keys.toList()
            distributions.setAdapter(ArrayAdapter(this, android.R.layout.simple_list_item_1,
                    ids.map { Distributions.name(it) }))

            fun pickDistribution(id: String) {
                val releases = byDistribution.getValue(id)
                versions.setAdapter(ArrayAdapter(this, android.R.layout.simple_list_item_1,
                        releases.map { it.release }))
                /* The newest stable release */
                val best = releases.lastOrNull { it.release.lowercase(Locale.ROOT) !in DEVELOPMENT }
                    ?: releases.last()
                versions.setText(best.release, false)
                pickVersion(best)
            }

            distributions.setOnItemClickListener { _, _, pos, _ -> pickDistribution(ids[pos]) }
            versions.setOnItemClickListener { _, _, pos, _ ->
                chosen?.let { pickVersion(byDistribution.getValue(it.distribution)[pos]) }
            }
            val first = if ("debian" in ids) "debian" else ids[0]
            distributions.setText(Distributions.name(first), false)
            pickDistribution(first)
            findViewById<View>(R.id.loading).visibility = View.GONE
            findViewById<View>(R.id.fields).visibility = View.VISIBLE
            ready = true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "images", e)
            message(e.message ?: e.toString())
        }
    }

    /* The name it would have, and how much the download is */
    private fun pickVersion(image: LxcImages.Image) {
        chosen = image
        findViewById<EditText>(R.id.name).setText(freeName(image.defaultName()))
        val versionLayout = findViewById<TextInputLayout>(R.id.version_layout)
        versionLayout.helperText = getString(R.string.download_size_unknown)
        sizeJob?.cancel()
        sizeJob = lifecycleScope.launch {
            val bytes = withContext(Dispatchers.IO) { LxcImages.downloadSize(image) }
            if (chosen === image && bytes >= 0) {
                versionLayout.helperText = getString(R.string.download_size,
                        Formatter.formatShortFileSize(this@NewContainerActivity, bytes))
            }
        }
    }

    /* NAME, or NAME-2, NAME-3...: one no container has */
    private fun freeName(name: String): String =
        generateSequence(1) { it + 1 }
            .map { if (it == 1) name else "$name-$it" }
            .first { it !in existing }

    private fun create() {
        if (!ready) return
        val image = chosen ?: return
        val s = sessions ?: return
        val nameLayout = findViewById<TextInputLayout>(R.id.name_layout)
        val n = findViewById<EditText>(R.id.name).text.toString().trim()
        val gb = findViewById<EditText>(R.id.size).text.toString().trim().toLongOrNull() ?: 0
        nameLayout.error = when {
            n.isEmpty() -> getString(R.string.name_required)
            n in existing -> getString(R.string.name_taken)
            else -> null
        }
        if (nameLayout.error != null || gb < 1) return
        /* Off this screen: in the service, its progress in the list and in a notification */
        startForegroundService(Intent(this, SessionService::class.java))
        s.createContainer(image, n, gb * GB)
        finish()
    }

    private fun message(text: String) {
        Snackbar.make(findViewById(R.id.new_root), text, Snackbar.LENGTH_LONG).show()
    }

    private companion object {
        const val TAG = "LinuxTerminal"
        const val DEFAULT_SIZE_GB = 8L
        const val GB = 1_000_000_000L
        /* Releases that are not the stable one of their distribution */
        val DEVELOPMENT = setOf(
            "edge", "snapshot", "unstable", "sisyphus", "forky", "tumbleweed", "10-stream")
    }
}
