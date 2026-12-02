package com.tanke.app

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsetsController
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.view.WindowInsets
import java.util.concurrent.Executors

class MainActivity : Activity() {
    companion object {
        private const val PICK_FILES = 4101
        private const val PICK_SEND_FOLDER = 4102
        private const val PICK_RECEIVE_FOLDER = 4103
        private const val STORAGE_PERMISSION = 4104
        private const val NAVY = 0xff17243a.toInt()
        private const val INK = 0xff1b2638.toInt()
        private const val MUTED = 0xff758197.toInt()
        private const val ACCENT = 0xffef7a3e.toInt()
        private const val SURFACE = 0xfff5f7fa.toInt()
        private const val LINE = 0xffe4e9ef.toInt()
    }

    private lateinit var storage: ReceiveStorage
    private lateinit var sender: TransferSender
    private var server: LanTransferServer? = null
    private var discovery: DiscoveryService? = null
    private val peers = linkedMapOf<String, TankePeer>()
    private val executor = Executors.newSingleThreadExecutor()
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var peersContainer: LinearLayout
    private lateinit var statusLabel: TextView
    private lateinit var destinationLabel: TextView
    private lateinit var storageAccessButton: Button
    private lateinit var storageRootButton: Button
    private lateinit var progress: ProgressBar
    private var pendingPeer: TankePeer? = null
    private var storagePromptShown = false
    @Volatile private var destroyed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        storage = ReceiveStorage(this)
        sender = TransferSender(this)
        if (savedInstanceState != null) {
            storagePromptShown = savedInstanceState.getBoolean("storage_prompt_shown")
            val id = savedInstanceState.getString("pending_peer_id")
            val name = savedInstanceState.getString("pending_peer_name")
            val address = savedInstanceState.getString("pending_peer_address")
            val port = savedInstanceState.getInt("pending_peer_port")
            if (id != null && name != null && address != null && port > 0) {
                pendingPeer = TankePeer(id, name, address, port)
            }
        }
        buildUi()
        configureSystemBars()

        try {
            val localServer = LanTransferServer(this, storage) { message -> setStatus(message) }
            server = localServer
            localServer.start()

            val localDiscovery = DiscoveryService(this, localServer.deviceId, localServer.deviceName, { peer ->
                handler.post {
                    if (destroyed) return@post
                    peers[peer.id] = peer
                    renderPeers()
                }
            }, { expiredId ->
                handler.post {
                    if (destroyed) return@post
                    peers.remove(expiredId)
                    renderPeers()
                }
            }, { message -> setStatus(message) })
            discovery = localDiscovery
            localDiscovery.start()
        } catch (e: Exception) {
            discovery?.stop()
            discovery = null
            server?.stop()
            server = null
            setStatus("Tanke abrió, pero no pudo iniciar la transferencia local: ${e.message ?: "error de red"}")
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("storage_prompt_shown", storagePromptShown)
        pendingPeer?.let { peer ->
            outState.putString("pending_peer_id", peer.id)
            outState.putString("pending_peer_name", peer.name)
            outState.putString("pending_peer_address", peer.address)
            outState.putInt("pending_peer_port", peer.port)
        }
        super.onSaveInstanceState(outState)
    }

    override fun onResume() {
        super.onResume()
        if (!::storage.isInitialized || !::destinationLabel.isInitialized) return
        updateStorageAccess()
        if (!storagePromptShown && storage.treeUri() == null && !storage.hasRootAccess()) {
            storagePromptShown = true
            AlertDialog.Builder(this)
                .setMessage("Para recibir archivos en la raíz del almacenamiento interno, concede acceso al almacenamiento.")
                .setPositiveButton("Dar acceso") { _, _ -> requestStorageAccess() }
                .setNegativeButton("Ahora no", null)
                .show()
        }
    }

    private fun updateStorageAccess() {
        destinationLabel.text = storage.receiveLocationLabel()
        storageAccessButton.visibility = if (storage.treeUri() == null && !storage.hasRootAccess()) View.VISIBLE else View.GONE
        storageRootButton.visibility = if (storage.treeUri() != null) View.VISIBLE else View.GONE
    }

    private fun requestStorageAccess() {
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
            } catch (_: ActivityNotFoundException) {
                try {
                    startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                } catch (_: ActivityNotFoundException) {
                    setStatus("Abre los ajustes de la aplicación y concede acceso a todos los archivos")
                }
            } catch (_: SecurityException) {
                setStatus("Abre los ajustes de la aplicación y concede acceso a todos los archivos")
            }
        } else {
            requestPermissions(arrayOf(android.Manifest.permission.WRITE_EXTERNAL_STORAGE), STORAGE_PERMISSION)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == STORAGE_PERMISSION) updateStorageAccess()
    }

    override fun onDestroy() {
        destroyed = true
        discovery?.stop()
        discovery = null
        server?.stop()
        server = null
        if (::sender.isInitialized) sender.cancelActiveTransfer()
        executor.shutdownNow()
        super.onDestroy()
    }

    private fun buildUi() {
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(SURFACE)
            val basePadding = intArrayOf(paddingLeft, paddingTop, paddingRight, paddingBottom)
            if (Build.VERSION.SDK_INT >= 30) {
                setOnApplyWindowInsetsListener { view, insets ->
                    val bars = insets.getInsets(WindowInsets.Type.systemBars())
                    view.setPadding(
                        basePadding[0] + bars.left,
                        basePadding[1] + bars.top,
                        basePadding[2] + bars.right,
                        basePadding[3] + bars.bottom
                    )
                    insets
                }
            }
        }
        val scroll = ScrollView(this)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(22), dp(20), dp(18))
        }

        val hero = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(NAVY, 22)
            setPadding(dp(22), dp(22), dp(22), dp(22))
        }
        val logoRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val mark = TextView(this).apply {
            text = "T"
            textSize = 24f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = rounded(ACCENT, 15)
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
        }
        val brand = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), 0, 0, 0)
        }
        brand.addView(label("Tanke", 25f, Color.WHITE, true))
        brand.addView(label("TRANSFERENCIA LOCAL", 10f, 0xffbdc9dc.toInt(), true).apply { letterSpacing = .12f })
        logoRow.addView(mark)
        logoRow.addView(brand)
        hero.addView(logoRow)
        hero.addView(label("Envía y recibe archivos entre tus dispositivos conectados a la misma Wi-Fi.", 14f, 0xffe2e8f1.toInt(), false).apply {
            setPadding(0, dp(18), 0, 0)
        })
        content.addView(hero, matchWidth())

        val receiveCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(Color.WHITE, 18, LINE)
            setPadding(dp(17), dp(16), dp(17), dp(16))
        }
        receiveCard.addView(label("Carpeta de recepción", 16f, INK, true))
        destinationLabel = label(storage.receiveLocationLabel(), 13f, MUTED, false).apply { setPadding(0, dp(6), 0, dp(12)) }
        receiveCard.addView(destinationLabel)
        storageAccessButton = button("Dar acceso al almacenamiento", Color.WHITE, NAVY).apply {
            setOnClickListener { requestStorageAccess() }
        }
        receiveCard.addView(storageAccessButton, matchWidth().apply { bottomMargin = dp(8) })
        storageRootButton = button("Usar raíz del almacenamiento", Color.WHITE, NAVY).apply {
            setOnClickListener {
                storage.useStorageRoot()
                updateStorageAccess()
                if (!storage.hasRootAccess()) requestStorageAccess()
            }
        }
        receiveCard.addView(storageRootButton, matchWidth().apply { bottomMargin = dp(8) })
        receiveCard.addView(button("Elegir carpeta", ACCENT, Color.WHITE).apply {
            setOnClickListener { chooseReceiveFolder() }
        }, matchWidth())
        content.addView(receiveCard, matchWidth().apply { topMargin = dp(18) })

        val sectionHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(25), 0, dp(12))
        }
        sectionHeader.addView(label("Dispositivos cercanos", 18f, INK, true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        sectionHeader.addView(button("Buscar", Color.WHITE, NAVY).apply {
            setPadding(dp(13), dp(9), dp(13), dp(9))
            setOnClickListener {
                peers.clear()
                renderPeers()
                setStatus("Buscando dispositivos en la red…")
                val activeDiscovery = discovery
                if (activeDiscovery == null) {
                    setStatus("La búsqueda local no está disponible. Cierra y vuelve a abrir Tanke para reintentar.")
                } else {
                    activeDiscovery.searchNow()
                }
            }
        })
        content.addView(sectionHeader)
        peersContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(peersContainer, matchWidth())
        scroll.addView(content)
        outer.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        val statusPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(Color.WHITE, 0, LINE)
            setPadding(dp(20), dp(13), dp(20), dp(16))
        }
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            progressTintList = ColorStateList.valueOf(ACCENT)
            indeterminateTintList = ColorStateList.valueOf(ACCENT)
            visibility = View.GONE
        }
        statusPanel.addView(progress, matchWidth().apply { bottomMargin = dp(8) })
        statusLabel = label("Listo para recibir", 13f, MUTED, false)
        statusPanel.addView(statusLabel)
        outer.addView(statusPanel, matchWidth())
        setContentView(outer)
        renderPeers()
    }

    @Suppress("DEPRECATION")
    private fun configureSystemBars() {
        if (Build.VERSION.SDK_INT >= 30) {
            if (Build.VERSION.SDK_INT < 35) {
                window.statusBarColor = SURFACE
                window.navigationBarColor = Color.WHITE
            }
            val lightBars = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            window.insetsController?.setSystemBarsAppearance(lightBars, lightBars)
        } else {
            window.statusBarColor = SURFACE
            window.navigationBarColor = Color.WHITE
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or
                View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        }
    }

    private fun renderPeers() {
        if (!::peersContainer.isInitialized) return
        peersContainer.removeAllViews()
        val items = peers.values.sortedBy { it.name.lowercase() }
        if (items.isEmpty()) {
            val empty = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                background = rounded(Color.WHITE, 18, LINE)
                setPadding(dp(18), dp(26), dp(18), dp(26))
            }
            empty.addView(label("Todavía no hay dispositivos", 15f, INK, true).apply { gravity = Gravity.CENTER })
            empty.addView(label("Abre Tanke en el otro equipo y conéctalos a la misma Wi-Fi.", 13f, MUTED, false).apply {
                gravity = Gravity.CENTER
                setPadding(dp(8), dp(7), dp(8), 0)
            })
            peersContainer.addView(empty, matchWidth())
            return
        }
        items.forEach { peer ->
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = rounded(Color.WHITE, 18, LINE)
                setPadding(dp(16), dp(15), dp(16), dp(15))
            }
            val nameRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            val glyph = TextView(this).apply {
                text = "↔"
                textSize = 19f
                setTextColor(ACCENT)
                gravity = Gravity.CENTER
                background = rounded(0xffffefe7.toInt(), 13)
                layoutParams = LinearLayout.LayoutParams(dp(42), dp(42))
            }
            val details = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), 0, 0, 0)
            }
            details.addView(label(peer.name, 15f, INK, true))
            details.addView(label(peer.address, 12f, MUTED, false).apply { setPadding(0, dp(3), 0, 0) })
            nameRow.addView(glyph)
            nameRow.addView(details)
            card.addView(nameRow)
            val actions = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(14), 0, 0)
            }
            actions.addView(button("Enviar archivos", ACCENT, Color.WHITE).apply {
                setOnClickListener { pendingPeer = peer; chooseFiles() }
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            actions.addView(button("Enviar carpeta", Color.WHITE, NAVY).apply {
                setOnClickListener { pendingPeer = peer; chooseFolder() }
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(9) })
            card.addView(actions)
            peersContainer.addView(card, matchWidth().apply { bottomMargin = dp(11) })
        }
    }

    private fun chooseFiles() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        openPicker(intent, PICK_FILES)
    }

    private fun chooseFolder() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
        openPicker(intent, PICK_SEND_FOLDER)
    }

    private fun chooseReceiveFolder() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
        openPicker(intent, PICK_RECEIVE_FOLDER)
    }

    private fun openPicker(intent: Intent, requestCode: Int) {
        try {
            startActivityForResult(intent, requestCode)
        } catch (e: ActivityNotFoundException) {
            setStatus("El dispositivo no dispone de un selector compatible para esta acción")
        } catch (e: SecurityException) {
            setStatus("No se pudo abrir el selector: ${e.message ?: "acceso denegado"}")
        }
    }

    @Deprecated("Uses the platform result API to avoid a runtime dependency")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK || data == null) return
        val uri = data.data
        when (requestCode) {
            PICK_FILES -> {
                val selected = selectedUris(data)
                val peer = pendingPeer ?: run { setStatus("Elige un dispositivo antes de enviar"); return }
                if (selected.isNotEmpty()) sendFiles(peer, selected)
            }
            PICK_SEND_FOLDER -> {
                if (uri != null) {
                    try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) { }
                    val peer = pendingPeer ?: run { setStatus("Elige un dispositivo antes de enviar"); return }
                    sendFolder(peer, uri)
                }
            }
            PICK_RECEIVE_FOLDER -> {
                if (uri != null) {
                    try {
                        storage.setTree(uri, data.flags)
                        updateStorageAccess()
                        setStatus("La recepción se guardará en la carpeta elegida")
                    } catch (e: Exception) {
                        setStatus("No se pudo guardar la carpeta elegida: ${e.message}")
                    }
                }
            }
        }
    }

    private fun selectedUris(data: Intent): List<Uri> {
        val result = mutableListOf<Uri>()
        val clip: ClipData? = data.clipData
        if (clip != null) {
            for (index in 0 until clip.itemCount) clip.getItemAt(index).uri?.let(result::add)
        }
        data.data?.let(result::add)
        return result.distinct()
    }

    private fun sendFiles(peer: TankePeer, uris: List<Uri>) {
        showProgress(true)
        setStatus("Enviando ${uris.size} archivo(s) a ${peer.name}…")
        executor.execute {
            var sent = 0
            var failed = 0
            var lastError: String? = null
            uris.forEachIndexed { index, uri ->
                val name = sender.displayName(uri)
                try {
                    sender.sendFile(peer, uri, name) { message -> setStatus(message) }
                    sent++
                } catch (e: Exception) {
                    failed++
                    lastError = e.message ?: "error de red"
                    setStatus("No se pudo enviar $name: $lastError")
                }
                if (index + 1 < uris.size) setStatus("${index + 1} de ${uris.size} archivos procesados…")
            }
            val summary = when {
                failed == 0 -> "Envío completado a ${peer.name}: $sent archivo(s)"
                sent == 0 -> "No se pudo enviar ningún archivo a ${peer.name}: ${lastError ?: "error de red"}"
                else -> "Envío parcial a ${peer.name}: $sent enviado(s), $failed fallido(s). Último error: ${lastError ?: "error de red"}"
            }
            setStatus(summary)
            showProgress(false)
        }
    }

    private fun sendFolder(peer: TankePeer, tree: Uri) {
        showProgress(true)
        executor.execute {
            try {
                sender.sendFolder(peer, tree) { message -> setStatus(message) }
                setStatus("Carpeta enviada a ${peer.name}")
            } catch (e: Exception) {
                setStatus("No se pudo enviar la carpeta: ${e.message ?: "error de red"}")
            } finally {
                showProgress(false)
            }
        }
    }

    private fun showProgress(show: Boolean) = handler.post {
        if (destroyed) return@post
        progress.visibility = if (show) View.VISIBLE else View.GONE
        progress.isIndeterminate = show
    }

    private fun setStatus(message: String) = handler.post {
        if (destroyed) return@post
        if (::statusLabel.isInitialized) statusLabel.text = message
    }

    private fun label(text: String, size: Float, color: Int, bold: Boolean): TextView = TextView(this).apply {
        this.text = text
        textSize = size
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun button(text: String, backgroundColor: Int, textColor: Int): Button = Button(this).apply {
        this.text = text
        textSize = 13f
        isAllCaps = false
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(textColor)
        backgroundTintList = ColorStateList.valueOf(backgroundColor)
        minHeight = dp(45)
        minimumHeight = dp(45)
        setPadding(dp(10), dp(8), dp(10), dp(8))
    }

    private fun rounded(color: Int, radius: Int, stroke: Int? = null): GradientDrawable = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
        if (stroke != null) setStroke(dp(1), stroke)
    }

    private fun matchWidth() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
