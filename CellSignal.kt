package com.superscan

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.telephony.CellInfo
import android.telephony.CellInfoGsm
import android.telephony.CellInfoLte
import android.telephony.CellInfoNr
import android.telephony.CellInfoWcdma
import android.telephony.CellSignalStrengthGsm
import android.telephony.CellSignalStrengthLte
import android.telephony.CellSignalStrengthNr
import android.telephony.PhoneStateListener
import android.telephony.SignalStrength
import android.telephony.SubscriptionInfo
import android.telephony.SubscriptionManager
import android.telephony.TelephonyCallback
import android.telephony.TelephonyDisplayInfo
import android.telephony.TelephonyManager
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

class CellSignal : Activity() {

    private lateinit var sim1View: SignalQualityView
    private lateinit var sim2View: SignalQualityView
    private lateinit var gpsLabel: TextView

    private lateinit var telephony: TelephonyManager
    private lateinit var subscriptions: SubscriptionManager
    private lateinit var connectivity: ConnectivityManager

    private val managers = mutableMapOf<Int, TelephonyManager>()
    private val listeners = mutableMapOf<Int, PhoneStateListener>()
    private val displayCallbacks = mutableMapOf<Int, TelephonyCallback>()
    private val readings = mutableMapOf<Int, Readings>()
    private val slotOf = mutableMapOf<Int, Int>()

    private val handler = Handler(Looper.getMainLooper())

    private var unmetered = false
    private var locationOff = true

    private val requestCode = 3201

    private data class Readings(
        var rxlev: Float = -113f,
        var rsrp: Float = -140f,
        var rsrq: Float = -19.5f,
        var snr: Float = -10f,
        var rssi: Float = -113f,
        var snrSourced: Boolean = false,
        var hasService: Boolean = false,
        var is2g: Boolean = false,
        var is3g: Boolean = false,
        var is5gAdvanced: Boolean = false,
        var generations: String = "",
        var bandLabel: String = "—",
        var bandTier: Int = 1,
        var bandwidthMhz: Float = 0f
    )

    private data class BandInfo(
        val label: String,
        val tier: Int,
        val bandwidthMhz: Float
    )

    // -------------------------------------------------------------- lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        requestWindowFeature(Window.FEATURE_NO_TITLE)

        sim1View = SignalQualityView(this).apply { simLabel = "SIM 1" }
        sim2View = SignalQualityView(this).apply { simLabel = "SIM 2" }

        val header = buildHeader()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COLOR_BG)

            addView(
                header,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )

            addView(
                sim1View,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
                )
            )

            addView(
                sim2View,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
                )
            )
        }

        setContentView(root)

        telephony = getSystemService(
            Context.TELEPHONY_SERVICE
        ) as TelephonyManager

        subscriptions = getSystemService(
            Context.TELEPHONY_SUBSCRIPTION_SERVICE
        ) as SubscriptionManager

        connectivity = getSystemService(
            Context.CONNECTIVITY_SERVICE
        ) as ConnectivityManager

        updateGpsHeader()

        requestAccess()

        handleShortcut(intent)
    }

    private fun buildHeader(): LinearLayout {
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(6))
        }

        val title = TextView(this).apply {
            text = "Signal Quality"
            setTextColor(Color.WHITE)
            textSize = 18f
            setTypeface(Typeface.DEFAULT_BOLD)
        }

        gpsLabel = TextView(this).apply {
            text = "GPS off"
            textSize = 13f
            setTypeface(Typeface.DEFAULT_BOLD)
        }

        header.addView(
            title,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )

        header.addView(
            gpsLabel,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )

        return header
    }

    private fun updateGpsHeader() {
        val text = if (locationOff) "GPS off" else "GPS on"
        val color = if (locationOff) COLOR_ALERT else COLOR_TEXT

        gpsLabel.post {
            gpsLabel.text = text
            gpsLabel.setTextColor(color)
        }
    }

    private fun requestAccess() {
        val required = arrayOf(
            Manifest.permission.READ_PHONE_STATE,
            Manifest.permission.ACCESS_FINE_LOCATION
        )

        val missing = required.filter {
            checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
        }

        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), requestCode)
        } else {
            startReading()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(
            requestCode, permissions, grantResults
        )

        if (requestCode == this.requestCode && permissionsGranted()) {
            startReading()
        }
    }

    private fun permissionsGranted(): Boolean {
        return checkSelfPermission(
            Manifest.permission.READ_PHONE_STATE
        ) == PackageManager.PERMISSION_GRANTED &&
            checkSelfPermission(
                Manifest.permission.ACCESS_FINE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
    }

    // ---------------------------------------------------------------- reading

    @Suppress("DEPRECATION")
    private fun startReading() {
        stopReading()

        readMeteredState()
        registerMeteredCallback()

        locationOff = locationIsOff()
        updateGpsHeader()
        handler.post(gpsPoller)

        val active = try {
            subscriptions.activeSubscriptionInfoList ?: emptyList()
        } catch (_: SecurityException) {
            emptyList()
        }

        val slots = active
            .filter { it.simSlotIndex in 0..1 }
            .sortedBy { it.simSlotIndex }

        for (info in slots) {
            val id = info.subscriptionId
            val slot = info.simSlotIndex
            val manager = telephony.createForSubscriptionId(id)
            val state = readings.getOrPut(id) { Readings() }

            slotOf[id] = slot

            applySimLabel(slot, simOperatorName(info))

            val listener = object : PhoneStateListener() {
                override fun onCellInfoChanged(
                    cellInfo: MutableList<CellInfo>?
                ) {
                    if (cellInfo != null) {
                        readCells(cellInfo, state, slot)
                    }
                }

                override fun onSignalStrengthsChanged(
                    signalStrength: SignalStrength?
                ) {
                    if (signalStrength != null) {
                        readSignalStrength(signalStrength, state, slot)
                    }
                }
            }

            managers[id] = manager
            listeners[id] = listener

            manager.listen(
                listener,
                PhoneStateListener.LISTEN_CELL_INFO or
                    PhoneStateListener.LISTEN_SIGNAL_STRENGTHS
            )

            registerDisplayCallback(id, manager, state, slot)

            try {
                readCells(manager.allCellInfo ?: emptyList(), state, slot)
            } catch (_: SecurityException) {
                // Wait for a permitted callback.
            }
        }

        refreshAll()
    }

    private fun registerDisplayCallback(
        id: Int,
        manager: TelephonyManager,
        state: Readings,
        slot: Int
    ) {
        if (Build.VERSION.SDK_INT < 31) return

        val callback = object : TelephonyCallback(),
            TelephonyCallback.DisplayInfoListener {

            override fun onDisplayInfoChanged(displayInfo: TelephonyDisplayInfo) {
                val override = displayInfo.overrideNetworkType

                state.is5gAdvanced =
                    override == OVERRIDE_NR_ADVANCED ||
                        override == OVERRIDE_NR_NSA_MMWAVE

                push(state, slot)
            }
        }

        displayCallbacks[id] = callback

        try {
            manager.registerTelephonyCallback(mainExecutor, callback)
        } catch (_: Throwable) {
            displayCallbacks.remove(id)
        }
    }

    // -------------------------------------------------------------- gps/data

    private fun locationIsOff(): Boolean {
        return try {
            val manager = getSystemService(Context.LOCATION_SERVICE)
                ?: return true

            val enabled = manager.javaClass
                .getMethod("isProviderEnabled", String::class.java)
                .invoke(manager, GPS_PROVIDER) as? Boolean
                ?: return true

            !enabled
        } catch (e: Throwable) {
            true
        }
    }

    private val gpsPoller = object : Runnable {
        override fun run() {
            val off = locationIsOff()

            if (off != locationOff) {
                locationOff = off
                updateGpsHeader()
            }

            handler.postDelayed(this, 3_000L)
        }
    }

    private fun isUnmeteredCellular(caps: NetworkCapabilities?): Boolean {
        if (caps == null) return false
        if (!caps.hasTransport(TRANSPORT_CELLULAR)) return false

        if (caps.hasCapability(CAP_NOT_METERED)) return true

        return caps.hasCapability(CAP_MMWAVE) &&
            caps.hasCapability(CAP_TEMPORARILY_NOT_METERED)
    }

    private fun readMeteredState() {
        if (Build.VERSION.SDK_INT < 24) {
            unmetered = false
            return
        }

        try {
            val caps = connectivity.getNetworkCapabilities(connectivity.activeNetwork)
            unmetered = isUnmeteredCellular(caps)
        } catch (e: Throwable) {
            unmetered = false
        }
    }

    private fun registerMeteredCallback() {
        if (Build.VERSION.SDK_INT < 24) return

        try {
            connectivity.registerDefaultNetworkCallback(
                object : ConnectivityManager.NetworkCallback() {

                    override fun onCapabilitiesChanged(
                        network: Network,
                        caps: NetworkCapabilities
                    ) {
                        val value = isUnmeteredCellular(caps)

                        if (value != unmetered) {
                            unmetered = value
                            refreshAll()
                        }
                    }

                    override fun onLost(network: Network) {
                        if (unmetered) {
                            unmetered = false
                            refreshAll()
                        }
                    }
                }
            )
        } catch (_: Throwable) {
            // Best effort.
        }
    }

    private fun refreshAll() {
        readings.forEach { (id, state) ->
            slotOf[id]?.let { slot -> push(state, slot) }
        }
    }

    // --------------------------------------------------------------- shortcuts

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShortcut(intent)
    }

    private fun handleShortcut(intent: Intent?) {
        when (intent?.action) {
            ACTION_COPY -> copyMetrics()
            ACTION_SETTINGS -> openNetworkSettings()
            ACTION_REFRESH -> refreshAll()
        }
    }

    private fun copyMetrics() {
        if (readings.isEmpty()) return

        val sb = StringBuilder()

        readings.forEach { (id, s) ->
            sb.append("SIM ").append((slotOf[id] ?: 0) + 1).append('\n')
            sb.append("gen=").append(s.generations).append('\n')
            sb.append("level=")
                .append("%.0f".format(if (s.is2g) s.rxlev else s.rsrp))
                .append('\n')
            sb.append("rsrq=").append("%.0f".format(s.rsrq)).append('\n')
            sb.append("snr=").append("%.0f".format(s.snr)).append('\n')
            sb.append("rssi=").append("%.0f".format(s.rssi)).append('\n')
            sb.append("band=").append(s.bandLabel).append('\n')
            sb.append("bw=").append("%.1f".format(s.bandwidthMhz)).append('\n')
        }

        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("signal", sb.toString()))

        Toast.makeText(this, "Metrics copied", Toast.LENGTH_SHORT).show()
    }

    private fun openNetworkSettings() {
        try {
            startActivity(Intent("android.settings.NETWORK_OPERATOR_SETTINGS"))
        } catch (_: Throwable) {
            try {
                startActivity(Intent("android.settings.WIRELESS_SETTINGS"))
            } catch (_: Throwable) {
                // Nothing to open.
            }
        }
    }

    private fun updateShortcut() {
        if (Build.VERSION.SDK_INT < 25) return

        val state = readings.values.firstOrNull() ?: return

        val label = "%.0f dBm".format(if (state.is2g) state.rxlev else state.rsrp)

        try {
            val sm = getSystemService(Context.SHORTCUT_SERVICE) as ShortcutManager

            sm.updateShortcuts(
                listOf(
                    ShortcutInfo.Builder(this, "refresh")
                        .setShortLabel("Refresh")
                        .setLongLabel(label)
                        .setIntent(
                            Intent(this, CellSignal::class.java)
                                .setAction(ACTION_REFRESH)
                        )
                        .build()
                )
            )
        } catch (_: Throwable) {
            // Launcher may have no room left.
        }
    }

    // ----------------------------------------------------------------- carrier

    private fun simOperatorName(info: SubscriptionInfo): String {
        val carrier = info.carrierName?.toString()?.trim().orEmpty()
        if (carrier.isNotEmpty()) return carrier

        return try {
            telephony.createForSubscriptionId(info.subscriptionId)
                .simOperatorName
                .trim()
        } catch (_: SecurityException) {
            ""
        }
    }

    private fun applySimLabel(slot: Int, operatorName: String) {
        val view = when (slot) {
            0 -> sim1View
            1 -> sim2View
            else -> return
        }

        val text = if (operatorName.isEmpty()) {
            "SIM ${slot + 1}"
        } else {
            "SIM ${slot + 1} · $operatorName"
        }

        view.post { view.simLabel = text }
    }

    // ------------------------------------------------------------------- cells

    private fun readCells(
        cells: List<CellInfo>,
        state: Readings,
        slot: Int
    ) {
        state.generations = detectedGenerations(cells)

        val supported = cells.filter {
            it is CellInfoGsm ||
                it is CellInfoWcdma ||
                it is CellInfoLte ||
                (Build.VERSION.SDK_INT >= 29 && it is CellInfoNr)
        }

        val registered = supported.firstOrNull { it.isRegistered }
        state.hasService = registered != null

        val cell = registered ?: supported.firstOrNull()
        if (cell == null) {
            push(state, slot)
            return
        }

        when (cell) {
            is CellInfoGsm -> {
                state.is2g = true
                state.is3g = false
                applyGsm(cell.cellSignalStrength, state)
                readBandInfo(cell)?.let { applyBand(it, state) }
            }

            is CellInfoWcdma -> {
                state.is2g = false
                state.is3g = true
                applyWcdma(cell.cellSignalStrength, state)
                readBandInfo(cell)?.let { applyBand(it, state) }
            }

            is CellInfoLte -> {
                state.is2g = false
                state.is3g = false
                applyLte(cell.cellSignalStrength, state)
                readBandInfo(cell)?.let { applyBand(it, state) }
            }

            is CellInfoNr -> {
                if (Build.VERSION.SDK_INT >= 29) {
                    state.is2g = false
                    state.is3g = false
                    applyNrReflective(cell.cellSignalStrength, state)
                    readBandInfo(cell)?.let { applyBand(it, state) }
                }
            }
        }

        push(state, slot)
    }

    private fun detectedGenerations(cells: List<CellInfo>): String {
        val present = LinkedHashSet<String>()

        for (c in cells) {
            when {
                c is CellInfoGsm -> present.add("2G")
                c is CellInfoWcdma -> present.add("3G")
                c is CellInfoLte -> present.add("4G")
                Build.VERSION.SDK_INT >= 29 && c is CellInfoNr -> present.add("5G")
            }
        }

        return present.joinToString("/")
    }

    private fun applyBand(info: BandInfo, state: Readings) {
        state.bandLabel = info.label
        state.bandTier = info.tier
        state.bandwidthMhz = info.bandwidthMhz
    }

    private fun readSignalStrength(
        signalStrength: SignalStrength,
        state: Readings,
        slot: Int
    ) {
        if (Build.VERSION.SDK_INT >= 29) {
            var sawPacketSwitched = false

            for (s in signalStrength.cellSignalStrengths) {
                when (s) {
                    is CellSignalStrengthGsm -> applyGsm(s, state)

                    is CellSignalStrengthLte -> {
                        applyLte(s, state)
                        sawPacketSwitched = true
                    }

                    is CellSignalStrengthNr -> {
                        applyNr(s, state)
                        sawPacketSwitched = true
                    }
                }
            }

            if (sawPacketSwitched) {
                state.is2g = false
                state.is3g = false
            } else if (!state.is2g) {
                for (s in signalStrength.cellSignalStrengths) {
                    applyWcdma(s, state)
                }
            }
        } else {
            applyLegacy(signalStrength, state)
        }

        push(state, slot)
    }

    private fun applyGsm(signal: Any, state: Readings) {
        val rxlev = readInt(signal, "getRssi") ?: return
        if (!isValid(rxlev, -113, -45)) return

        state.rxlev = rxlev.toFloat()
        state.rssi = rxlev.toFloat()
    }

    private fun applyLte(s: CellSignalStrengthLte, state: Readings) {
        update(s.rsrp, -140, -44) { state.rsrp = it }
        update(s.rsrq, -20, -3) { state.rsrq = it }
        update(s.rssi, -113, -51) { state.rssi = it }

        if (isValid(s.rssnr, -30, 40)) {
            state.snr = s.rssnr.toFloat()
            state.snrSourced = true
        } else {
            val raw = readInt(s, "getSnr")
            if (raw != null && isValid(raw, -300, 400)) {
                state.snr = if (abs(raw) > 60) raw / 10f else raw.toFloat()
                state.snrSourced = true
            }
        }
    }

    private fun applyNr(s: CellSignalStrengthNr, state: Readings) {
        update(s.ssRsrp, -156, -31) { state.rsrp = it }
        update(s.ssRsrq, -43, -3) { state.rsrq = it }

        if (isValid(s.ssSinr, -23, 40)) {
            state.snr = s.ssSinr.toFloat()
            state.snrSourced = true
        }

        if (state.rssi == -113f) {
            state.rssi = (s.ssRsrp + 11).toFloat()
        }
    }

    private fun applyNrReflective(signal: Any, state: Readings) {
        readInt(signal, "getSsRsrp")?.let { value ->
            update(value, -156, -31) { state.rsrp = it }
        }

        readInt(signal, "getSsRsrq")?.let { value ->
            update(value, -43, -3) { state.rsrq = it }
        }

        readInt(signal, "getSsSinr")?.let { value ->
            if (isValid(value, -23, 40)) {
                state.snr = value.toFloat()
                state.snrSourced = true
            }
        }
    }

    private fun applyWcdma(signal: Any, state: Readings) {
        val rscp = readInt(signal, "getRscp")
        val ecno = readInt(signal, "getEcNo")
        if (rscp == null && ecno == null) return

        state.is2g = false
        state.is3g = true

        if (rscp != null) {
            update(rscp, -120, -25) { state.rsrp = it }
        }

        if (ecno != null && isValid(ecno, -30, 5)) {
            state.snr = ecno.toFloat()
            state.snrSourced = true
        }

        readInt(signal, "getRssi")?.let { v ->
            update(v, -113, -25) { state.rssi = it }
        }
    }

    private fun applyLegacy(ss: SignalStrength, state: Readings) {
        readInt(ss, "getLteRsrp")?.let { v ->
            update(v, -140, -44) { state.rsrp = it }
        }

        readInt(ss, "getLteRsrq")?.let { v ->
            update(v, -20, -3) { state.rsrq = it }
        }

        readInt(ss, "getLteRssi")?.let { v ->
            update(v, -113, -51) { state.rssi = it }
        }

        val snr = readInt(ss, "getLteRssnr")
        if (snr != null && isValid(snr, -300, 400)) {
            state.snr = if (abs(snr) > 60) snr / 10f else snr.toFloat()
            state.snrSourced = true
        }
    }

    // -------------------------------------------------------------------- band

    /**
     * Channel bandwidth is reported in kHz and can legitimately be 40 MHz
     * (40000 kHz) or wider on NR, so nothing here caps it at 20.
     */
    private fun readBandInfo(cell: CellInfo): BandInfo? {
        val identity = readObject(cell, "getCellIdentity") ?: return null

        val bwKhz = readInt(identity, "getBandwidth") ?: 0
        val bw = if (bwKhz > 0) bwKhz / 1000f else 0f

        val earfcn = readInt(identity, "getEarfcn")
        if (earfcn != null) {
            val band = bandFromEarfcn(earfcn) ?: return null
            val mhz = frequencyOf(band)
            return BandInfo("B$band · $mhz", tierOf(mhz.toFloat()), bw)
        }

        val nrarfcn = readInt(identity, "getNrarfcn")
        if (nrarfcn != null) {
            val mhz = if (nrarfcn < 600000) {
                nrarfcn * 0.005f
            } else {
                3000f + (nrarfcn - 600000) * 0.015f
            }
            return BandInfo("NR · ${mhz.toInt()}", tierOf(mhz), bw)
        }

        val uarfcn = readInt(identity, "getUarfcn")
        if (uarfcn != null) {
            val mhz = when {
                uarfcn in 10562..10838 -> 2100
                uarfcn in 2937..3088 -> 900
                uarfcn in 4357..4458 -> 1800
                else -> 0
            }
            return BandInfo(
                if (mhz > 0) "UMTS · $mhz" else "UMTS",
                tierOf(mhz.toFloat()),
                5f
            )
        }

        val arfcn = readInt(identity, "getArfcn")
        if (arfcn != null) {
            val mhz = when {
                arfcn in 0..124 || arfcn in 975..1023 -> 900
                arfcn in 512..885 -> 1800
                else -> 0
            }
            return BandInfo(
                if (mhz > 0) "GSM · $mhz" else "GSM",
                tierOf(mhz.toFloat()),
                0.2f
            )
        }

        return null
    }

    private fun bandFromEarfcn(earfcn: Int): Int? {
        for (range in EARFCN_BANDS) {
            if (earfcn in range[0]..range[1]) return range[2]
        }
        return null
    }

    private fun frequencyOf(band: Int): Int = when (band) {
        1 -> 2100
        2 -> 1900
        3 -> 1800
        4 -> 1700
        5 -> 850
        7 -> 2600
        8 -> 900
        12, 13, 17, 28 -> 700
        20 -> 800
        38 -> 2600
        40 -> 2300
        41 -> 2500
        else -> 0
    }

    private fun tierOf(mhz: Float): Int = when {
        mhz <= 0f -> 1
        mhz < 1000f -> 0
        mhz < 2300f -> 1
        else -> 2
    }

    private fun push(state: Readings, slot: Int) {
        val target = when (slot) {
            0 -> sim1View
            1 -> sim2View
            else -> return
        }

        val snr = when {
            state.snrSourced -> state.snr

            !state.is2g && !state.is3g && state.rsrq > -20f ->
                (-state.rsrq - 3f).coerceIn(-10f, 30f)

            else -> state.snr
        }

        val generations = if (state.is5gAdvanced &&
            state.generations.contains("5G")
        ) {
            state.generations.replace("5G", "5G+")
        } else {
            state.generations
        }

        val unmeteredNow = unmetered

        target.post {
            target.mode = when {
                state.is2g -> SignalQualityView.Mode.GSM
                state.is3g -> SignalQualityView.Mode.WCDMA
                else -> SignalQualityView.Mode.LTE
            }

            target.setMetrics(
                SignalQualityView.Metrics(
                    rxlev = state.rxlev,
                    rsrp = state.rsrp,
                    rsrq = state.rsrq,
                    snr = snr,
                    rssi = state.rssi,
                    hasService = state.hasService,
                    generations = generations,
                    band = state.bandLabel,
                    bandTier = state.bandTier,
                    bandwidthMhz = state.bandwidthMhz,
                    unmetered = unmeteredNow
                )
            )
        }

        updateShortcut()
    }

    // ----------------------------------------------------------------- helpers

    private fun readObject(target: Any, method: String): Any? {
        return try {
            target.javaClass.getMethod(method).invoke(target)
        } catch (_: Throwable) {
            null
        }
    }

    private fun readInt(target: Any, method: String): Int? {
        return try {
            val value = target.javaClass
                .getMethod(method)
                .invoke(target) as? Int

            if (value == null ||
                value == Int.MAX_VALUE ||
                value == CellInfo.UNAVAILABLE
            ) {
                null
            } else {
                value
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun isValid(value: Int, min: Int, max: Int): Boolean =
        value != Int.MAX_VALUE &&
            value != CellInfo.UNAVAILABLE &&
            value in min..max

    private inline fun update(
        value: Int,
        min: Int,
        max: Int,
        assign: (Float) -> Unit
    ) {
        if (isValid(value, min, max)) {
            assign(value.toFloat())
        }
    }

    @Suppress("DEPRECATION")
    private fun stopReading() {
        handler.removeCallbacks(gpsPoller)

        managers.forEach { (id, manager) ->
            listeners[id]?.let {
                manager.listen(it, PhoneStateListener.LISTEN_NONE)
            }

            if (Build.VERSION.SDK_INT >= 31) {
                displayCallbacks[id]?.let {
                    try {
                        manager.unregisterTelephonyCallback(it)
                    } catch (_: Throwable) {
                        // Already gone.
                    }
                }
            }
        }

        managers.clear()
        listeners.clear()
        displayCallbacks.clear()
    }

    override fun onResume() {
        super.onResume()

        if (::telephony.isInitialized && permissionsGranted()) {
            startReading()
        }
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(gpsPoller)
    }

    override fun onDestroy() {
        stopReading()
        super.onDestroy()
    }

    private companion object {
        const val ACTION_REFRESH = "com.superscan.action.REFRESH"
        const val ACTION_COPY = "com.superscan.action.COPY"
        const val ACTION_SETTINGS = "com.superscan.action.SETTINGS"

        const val GPS_PROVIDER = "gps"

        const val TRANSPORT_CELLULAR = 0
        const val CAP_NOT_METERED = 11
        const val CAP_TEMPORARILY_NOT_METERED = 22
        const val CAP_MMWAVE = 24

        const val OVERRIDE_NR_NSA_MMWAVE = 4
        const val OVERRIDE_NR_ADVANCED = 5

        val COLOR_BG = Color.rgb(20, 28, 40)
        val COLOR_ALERT = Color.rgb(255, 92, 92)
        val COLOR_TEXT = Color.rgb(200, 205, 212)

        val EARFCN_BANDS = listOf(
            intArrayOf(0, 599, 1),
            intArrayOf(600, 1199, 2),
            intArrayOf(1200, 1949, 3),
            intArrayOf(1950, 2399, 4),
            intArrayOf(2400, 2649, 5),
            intArrayOf(2750, 3449, 7),
            intArrayOf(3450, 3799, 8),
            intArrayOf(5010, 5179, 12),
            intArrayOf(5180, 5279, 13),
            intArrayOf(5730, 5849, 17),
            intArrayOf(6150, 6449, 20),
            intArrayOf(9210, 9659, 28),
            intArrayOf(37750, 38249, 38),
            intArrayOf(38650, 39649, 40),
            intArrayOf(39650, 41589, 41)
        )
    }
}

/**
 * Signal widget.
 *
 *  5G / 4G : RSRP rectangle, full-height SNR bar, RSRQ triangle
 *  3G      : RSCP rectangle, Ec/Io bar, no triangle
 *  2G      : RXLEV rectangle only
 *
 *  All in-shape values share one style: same size as their tag, bold, with a
 *  dark outline. Only the position differs per shape.
 */
class SignalQualityView(context: Context) : View(context) {

    enum class Mode { GSM, WCDMA, LTE }

    var simLabel: String = "SIM"
        set(value) {
            field = value
            invalidate()
        }

    var showReadouts: Boolean = true
        set(value) {
            field = value
            invalidate()
        }

    var mode: Mode = Mode.LTE
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    data class Metrics(
        val rxlev: Float = -113f,
        val rsrp: Float = -140f,
        val rsrq: Float = -19.5f,
        val snr: Float = -10f,
        val rssi: Float = -113f,
        val hasService: Boolean = true,
        val generations: String = "",
        val band: String = "—",
        val bandTier: Int = 1,
        val bandwidthMhz: Float = 0f,
        val unmetered: Boolean = false
    )

    private var metrics = Metrics()

    private val d = resources.displayMetrics.density

    private val borderPx = 5f

    private val bold: Typeface = Typeface.DEFAULT_BOLD
    private val normal: Typeface = Typeface.DEFAULT

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)

    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = borderPx
        color = Color.BLACK
        strokeJoin = Paint.Join.MITER
    }

    private val frame = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = borderPx * 0.8f
        color = Color.rgb(242, 239, 228)
    }

    private val text = Paint(Paint.ANTI_ALIAS_FLAG)

    private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3.5f
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
        color = Color.argb(235, 8, 12, 18)
    }

    private val wavePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f
        color = Color.argb(150, 242, 239, 228)
        strokeCap = Paint.Cap.ROUND
    }

    private val triangle = Path()
    private val wave = Path()

    fun setMetrics(value: Metrics) {
        metrics = value
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = resolveSize(suggestedMinimumWidth, widthMeasureSpec)
        setMeasuredDimension(w, resolveSize((310f * d).toInt(), heightMeasureSpec))
    }

    // ----------------------------------------------------------------- ranges

    private val is2g: Boolean get() = mode == Mode.GSM
    private val is3g: Boolean get() = mode == Mode.WCDMA

    private val dead: Boolean get() = !metrics.hasService

    private val levelValue: Float
        get() = if (is2g) metrics.rxlev else metrics.rsrp

    private val levelWorst: Float get() = when {
        is2g -> -113f
        is3g -> -120f
        else -> -140f
    }

    private val levelBest: Float get() = when {
        is2g -> -48f
        is3g -> -50f
        else -> -44f
    }

    private val snrWorst: Float get() = if (is3g) -20f else -10f
    private val snrBest: Float get() = if (is3g) -1f else 30f

    // ------------------------------------------------------------------- draw

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        canvas.drawColor(BG)

        val padX = 16f * d
        val w = width - 2f * padX
        if (w < 60f * d) return

        val titleSize = 22f * d
        text.typeface = bold
        text.color = if (dead) COLOR_LABEL_DIM else Color.WHITE
        text.textSize = titleSize
        text.isFakeBoldText = true
        drawOutlined(canvas, simLabel, padX, padX + titleSize)

        val rRssi = rating(metrics.rssi, -113f, -51f)
        val rLevel = rating(levelValue, levelWorst, levelBest)
        val rSnr = rating(metrics.snr, snrWorst, snrBest)
        val rRsrq = rating(metrics.rsrq, -19.5f, -3f)

        // 40 MHz is the full-scale channel width, so nothing saturates early
        val rBw = (metrics.bandwidthMhz / BW_FULL_SCALE_MHZ).coerceIn(0f, 1f)

        if (showReadouts) {
            text.typeface = normal
            text.isFakeBoldText = false
            text.textSize = 12f * d
            text.color = readoutColor(rRssi)
            val rssi = "RSSI  %.0f dBm".format(metrics.rssi)
            drawOutlined(
                canvas,
                rssi,
                width - padX - text.measureText(rssi),
                padX + titleSize * 0.85f
            )
        }

        val frameTop = padX + titleSize + 10f * d
        val frameH = (w * 0.40f).coerceAtLeast(78f * d)

        val outer = RectF(padX, frameTop, padX + w, frameTop + frameH)
        canvas.drawRect(outer, frame)

        val inset = 12f * d
        val inner = RectF(
            outer.left + inset, outer.top + inset,
            outer.right - inset, outer.bottom - inset
        )

        val pad = 10f * d
        val labelSize = 10f * d

        val shapesTop = inner.top + pad
        val shapesBottom = inner.bottom - pad

        // ---- level shape --------------------------------------------------
        val rectW = inner.width() * (0.26f + 0.74f * rLevel)
        val levelRect = RectF(inner.left, inner.top, inner.left + rectW, inner.bottom)

        fill.color = shapeColor(rLevel)
        canvas.drawRect(levelRect, fill)
        canvas.drawRect(levelRect, edge)

        val barW = inner.width() * 0.085f
        val trackLeft = levelRect.left + pad
        val labelColumnX = trackLeft + barW + 10f * d

        val tag = when {
            is2g -> "RXLEV"
            is3g -> "RSCP"
            else -> "RSRP"
        }

        // level tag + value : top, right of the bar (or at the corner on 2G)
        val tagX = if (is2g) levelRect.left + pad else labelColumnX
        val line1 = inner.top + pad + labelSize

        text.typeface = normal
        text.isFakeBoldText = false
        text.textSize = labelSize
        text.color = labelColor(rLevel)
        drawOutlined(canvas, tag, tagX, line1)

        text.typeface = bold
        text.isFakeBoldText = true
        text.color = valueColor(rLevel)
        drawOutlined(
            canvas,
            "%.0f dBm".format(levelValue),
            tagX + text.measureText(tag) + 5f * d,
            line1
        )

        // ---- SNR / Ec-Io : full height track -------------------------------
        if (!is2g) {
            val track = RectF(
                trackLeft,
                shapesTop,
                trackLeft + barW,
                shapesBottom
            )

            fill.color = TRACK_EMPTY
            canvas.drawRect(track, fill)

            val fillH = track.height() * (0.04f + 0.96f * rSnr)
            val fillTop = track.bottom - fillH

            fill.color = shapeColor(rSnr)
            canvas.drawRect(RectF(track.left, fillTop, track.right, track.bottom), fill)

            canvas.drawRect(track, edge)

            // value on the fill, centred in the bar
            text.typeface = bold
            text.isFakeBoldText = true
            text.textSize = labelSize
            text.color = valueColor(rSnr)
            val snrValue = "%.0f".format(metrics.snr)
            drawOutlined(
                canvas,
                snrValue,
                track.centerX() - text.measureText(snrValue) / 2f,
                (fillTop + labelSize).coerceAtMost(track.bottom - 1f * d)
            )

            // tag at the bottom, right of the bar
            text.typeface = normal
            text.isFakeBoldText = false
            text.textSize = labelSize
            text.color = labelColor(rSnr)
            drawOutlined(
                canvas,
                if (is3g) "Ec/Io" else "SNR",
                labelColumnX,
                shapesBottom
            )

            // ---- RSRQ ------------------------------------------------------
            if (!is3g) {
                val leftLimit = labelColumnX
                val rightLimit = levelRect.right - pad
                val avail = rightLimit - leftLimit

                if (avail > 6f * d) {
                    val maxAlt = shapesBottom - shapesTop

                    val baseMax = min(inner.width() * 0.28f, avail)
                    val baseMin = baseMax * 0.16f
                    val altMin = baseMax * 0.38f

                    val base = baseMin + (baseMax - baseMin) * rRsrq
                    val alt = altMin + (maxAlt - altMin) * (1f - rRsrq)

                    val bx = rightLimit
                    val by = shapesBottom

                    triangle.reset()
                    triangle.moveTo(bx, by)
                    triangle.lineTo(bx, by - alt)
                    triangle.lineTo(bx - base, by)
                    triangle.close()

                    fill.color = shapeColor(rRsrq)
                    canvas.drawPath(triangle, fill)
                    canvas.drawPath(triangle, edge)

                    // tag at mid height, right-aligned against the hypotenuse
                    val midY = (shapesTop + shapesBottom) / 2f
                    val hypX = bx - base * (by - midY) / alt.coerceAtLeast(1f)

                    text.typeface = normal
                    text.isFakeBoldText = false
                    text.textSize = labelSize
                    text.color = labelColor(rRsrq)

                    val rsrqTag = "RSRQ"
                    val tagRight = (hypX - 8f * d).coerceAtLeast(leftLimit)
                    drawOutlined(
                        canvas,
                        rsrqTag,
                        (tagRight - text.measureText(rsrqTag))
                            .coerceAtLeast(leftLimit),
                        midY
                    )

                    // value inside the triangle, same style as the others
                    text.typeface = bold
                    text.isFakeBoldText = true
                    text.textSize = labelSize
                    text.color = valueColor(rRsrq)

                    val rsrqValue = "%.0f".format(metrics.rsrq)
                    val valueWidth = text.measureText(rsrqValue)

                    val valueX = (bx - base / 2f - valueWidth / 2f)
                        .coerceAtLeast(leftLimit)

                    drawOutlined(canvas, rsrqValue, valueX, by - 5f * d)
                }
            }
        }

        // ---- data table ----------------------------------------------------
        if (showReadouts) {
            val tableTop = outer.bottom + 12f * d
            val rowH = 16f * d
            val gap = 3.5f * d
            val half = (w - gap) / 2f

            drawGenerationRow(
                canvas,
                RectF(padX, tableTop, padX + w, tableTop + rowH)
            )

            val gridTop = tableTop + rowH + gap

            val cells = ArrayList<TableRow>(8)

            cells.add(TableRow(tag, "%.0f dBm".format(levelValue), rLevel))

            if (!is2g) {
                cells.add(
                    TableRow(
                        if (is3g) "Ec/Io" else "SNR",
                        "%.0f dB".format(metrics.snr),
                        rSnr
                    )
                )
            }

            if (!is2g && !is3g) {
                cells.add(TableRow("RSRQ", "%.0f dB".format(metrics.rsrq), rRsrq))
            }

            cells.add(TableRow("RSSI", "%.0f dBm".format(metrics.rssi), rRssi))

            cells.add(
                TableRow(
                    "Unmetered",
                    if (metrics.unmetered) "on" else "off",
                    if (metrics.unmetered) 1f else 0.12f
                )
            )

            cells.add(TableRow("Band", metrics.band, 1f, metrics.bandTier))

            cells.add(
                TableRow(
                    "BW",
                    if (metrics.bandwidthMhz >= 1f) {
                        "%.0f MHz".format(metrics.bandwidthMhz)
                    } else if (metrics.bandwidthMhz > 0f) {
                        "%.1f MHz".format(metrics.bandwidthMhz)
                    } else {
                        "—"
                    },
                    rBw,
                    -1,
                    true
                )
            )

            for (index in cells.indices) {
                val row = index / 2
                val col = index % 2
                val top = gridTop + row * (rowH + gap)
                val left = padX + col * (half + gap)

                drawTableRow(
                    canvas,
                    RectF(left, top, left + half, top + rowH),
                    cells[index]
                )
            }
        }
    }

    // ------------------------------------------------------------------ table

    private class TableRow(
        val label: String,
        val value: String,
        val rating: Float,
        val waveTier: Int = -1,
        val withBar: Boolean = false,
        val tint: Int? = null
    )

    private fun drawTableRow(canvas: Canvas, rect: RectF, row: TableRow) {
        val r = row.rating.coerceIn(0f, 1f)
        val off = dead || r <= UNUSEABLE_RATING

        if (row.withBar) {
            val barW = rect.width() * (0.10f + 0.90f * r)
            fill.color = blend(BG, if (off) COLOR_DULL else spectrum(r), 0.45f)
            canvas.drawRoundRect(
                RectF(rect.left, rect.top, rect.left + barW, rect.bottom),
                3f * d, 3f * d, fill
            )
        }

        if (row.waveTier >= 0) {
            drawWave(canvas, rect, waveLength(row.waveTier))
        }

        val baseline = rect.centerY() - (text.descent() + text.ascent()) / 2f

        text.typeface = normal
        text.isFakeBoldText = false
        text.textSize = 11f * d
        text.color = row.tint ?: if (off) COLOR_LABEL_DIM else COLOR_LABEL
        drawOutlined(canvas, row.label, rect.left + 5f * d, baseline)

        text.typeface = bold
        text.isFakeBoldText = true
        text.color = row.tint ?: if (off) COLOR_READOUT_DIM else COLOR_VALUE
        drawOutlined(
            canvas,
            row.value,
            rect.right - 5f * d - text.measureText(row.value),
            baseline
        )
    }

    private fun drawGenerationRow(canvas: Canvas, rect: RectF) {
        val value = metrics.generations.ifEmpty { "—" }

        val baseline = rect.centerY() - (text.descent() + text.ascent()) / 2f

        text.typeface = bold
        text.isFakeBoldText = true
        text.textSize = 13f * d
        text.color = if (dead) COLOR_LABEL_DIM else COLOR_VALUE

        drawOutlined(
            canvas,
            value,
            rect.centerX() - text.measureText(value) / 2f,
            baseline
        )
    }

    private fun drawWave(canvas: Canvas, rect: RectF, wavelength: Float) {
        if (rect.width() < wavelength) return

        wave.reset()

        val midY = rect.centerY()
        val amp = min(rect.height() * 0.26f, 4.5f * d)
        val half = wavelength / 2f
        val limit = rect.right - 3f * d

        var x = rect.left + 3f * d
        var up = true

        wave.moveTo(x, midY)

        while (x < limit) {
            val next = min(x + half, limit)
            val peak = if (up) midY - amp else midY + amp

            wave.quadTo(x + (next - x) / 2f, peak, next, midY)

            x = next
            up = !up
        }

        canvas.drawPath(wave, wavePaint)
    }

    private fun waveLength(tier: Int): Float = when (tier) {
        0 -> 20f * d
        2 -> 7f * d
        else -> 12f * d
    }

    // ---------------------------------------------------------------- helpers

    private fun drawOutlined(canvas: Canvas, s: String, x: Float, y: Float) {
        outline.textSize = text.textSize
        outline.isFakeBoldText = text.isFakeBoldText
        outline.typeface = text.typeface

        canvas.drawText(s, x, y, outline)
        canvas.drawText(s, x, y, text)
    }

    private fun rating(v: Float, worst: Float, best: Float): Float =
        ((v - worst) / (best - worst)).coerceIn(0f, 1f)

    private fun spectrum(r: Float): Int =
        Color.HSVToColor(
            floatArrayOf(120f * r.coerceIn(0f, 1f), 0.85f, 0.95f)
        )

    private fun blend(a: Int, b: Int, t: Float): Int {
        val f = t.coerceIn(0f, 1f)
        return Color.rgb(
            (Color.red(a) + (Color.red(b) - Color.red(a)) * f).toInt(),
            (Color.green(a) + (Color.green(b) - Color.green(a)) * f).toInt(),
            (Color.blue(a) + (Color.blue(b) - Color.blue(a)) * f).toInt()
        )
    }

    private fun shapeColor(r: Float): Int =
        if (dead || r <= UNUSEABLE_RATING) COLOR_DULL else spectrum(r)

    private fun labelColor(r: Float): Int =
        if (dead || r <= UNUSEABLE_RATING) COLOR_LABEL_DIM else COLOR_LABEL

    private fun valueColor(r: Float): Int =
        if (dead || r <= UNUSEABLE_RATING) COLOR_READOUT_DIM else COLOR_VALUE

    private fun readoutColor(r: Float): Int =
        if (dead || r <= UNUSEABLE_RATING) COLOR_READOUT_DIM else COLOR_READOUT

    private companion object {
        const val UNUSEABLE_RATING = 0.22f

        /** Channel width that fills the BW bar. 40 MHz so 40 is not clamped. */
        const val BW_FULL_SCALE_MHZ = 40f

        val BG = Color.rgb(20, 28, 40)
        val TRACK_EMPTY = Color.rgb(30, 38, 50)
        val COLOR_DULL = Color.rgb(70, 76, 86)
        val COLOR_LABEL = Color.rgb(242, 239, 228)
        val COLOR_LABEL_DIM = Color.rgb(128, 132, 140)
        val COLOR_VALUE = Color.WHITE
        val COLOR_READOUT = Color.rgb(200, 205, 212)
        val COLOR_READOUT_DIM = Color.rgb(104, 110, 120)
    }
}