package com.kue.nfcreader

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Color
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.tech.IsoDep
import android.nfc.tech.MifareClassic
import android.nfc.tech.NfcF
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.speech.tts.TextToSpeech
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

private data class PurseCandidate(
    val amount: Long,
    val source: String,
    val score: Int
)

class MainActivity : AppCompatActivity(), NfcAdapter.ReaderCallback {

    private lateinit var rootContainer: FrameLayout
    private lateinit var webView: WebView
    private var nfcAdapter: NfcAdapter? = null
    private val nfcExecutor = Executors.newSingleThreadExecutor()
    private val isScanning = AtomicBoolean(false)

    private var tts: TextToSpeech? = null
    @Volatile
    private var ttsReady: Boolean = false
    @Volatile
    private var voiceReaderEnabled: Boolean = true

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        WindowCompat.setDecorFitsSystemWindows(window, false)

        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val res = tts?.setLanguage(Locale("id", "ID"))
                if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                    tts?.setLanguage(Locale.getDefault())
                }
                tts?.setSpeechRate(1.02f)
                ttsReady = true
            }
        }

        webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.cacheMode = WebSettings.LOAD_DEFAULT
            settings.mediaPlaybackRequiresUserGesture = false
            webViewClient = WebViewClient()
            webChromeClient = WebChromeClient()
            addJavascriptInterface(NativeNfcBridge(), "AndroidNFC")
        }

        rootContainer = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#070b14"))
            addView(
                webView,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
        }

        setContentView(rootContainer)

        ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { view, windowInsets ->
            val insets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(insets.left, insets.top, insets.right, insets.bottom)
            windowInsets
        }
        ViewCompat.requestApplyInsets(rootContainer)

        WindowInsetsControllerCompat(window, window.decorView).isAppearanceLightStatusBars = false

        webView.loadUrl("file:///android_asset/index.html")
        nfcAdapter = NfcAdapter.getDefaultAdapter(this)

        intent?.let { handleNfcIntent(it) }
    }

    override fun onResume() {
        super.onResume()
        enableInstantReaderMode()
    }

    override fun onPause() {
        super.onPause()
        disableInstantReaderMode()
    }

    override fun onDestroy() {
        disableInstantReaderMode()
        nfcExecutor.shutdownNow()
        try {
            tts?.stop()
            tts?.shutdown()
        } catch (_: Exception) {
        }
        super.onDestroy()
    }

    private fun enableInstantReaderMode() {
        val adapter = nfcAdapter ?: return
        try {
            if (adapter.isEnabled) {
                val flags = NfcAdapter.FLAG_READER_NFC_A or
                    NfcAdapter.FLAG_READER_NFC_B or
                    NfcAdapter.FLAG_READER_NFC_F or
                    NfcAdapter.FLAG_READER_NFC_V or
                    NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK or
                    NfcAdapter.FLAG_READER_NO_PLATFORM_SOUNDS
                val extras = Bundle().apply {
                    putInt(NfcAdapter.EXTRA_READER_PRESENCE_CHECK_DELAY, 250)
                }
                adapter.enableReaderMode(this, this, flags, extras)
            }
        } catch (_: Exception) {
        }
    }

    private fun disableInstantReaderMode() {
        try {
            nfcAdapter?.disableReaderMode(this)
        } catch (_: Exception) {
        }
    }

    override fun onTagDiscovered(tag: Tag?) {
        if (tag == null) return
        if (!isScanning.compareAndSet(false, true)) return

        triggerHapticFeedback()
        runOnUiThread {
            webView.evaluateJavascript(
                "window.onNativeCardScanning && window.onNativeCardScanning();",
                null
            )
        }

        nfcExecutor.execute {
            try {
                processCardTag(tag)
            } finally {
                isScanning.set(false)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleNfcIntent(intent)
    }

    private fun handleNfcIntent(intent: Intent) {
        val action = intent.action
        if (NfcAdapter.ACTION_TECH_DISCOVERED == action ||
            NfcAdapter.ACTION_TAG_DISCOVERED == action ||
            NfcAdapter.ACTION_NDEF_DISCOVERED == action
        ) {
            val tag: Tag? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(NfcAdapter.EXTRA_TAG, Tag::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(NfcAdapter.EXTRA_TAG)
            }
            tag?.let { onTagDiscovered(it) }
        }
    }

    private fun triggerHapticFeedback() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator?.vibrate(
                    VibrationEffect.createOneShot(45, VibrationEffect.DEFAULT_AMPLITUDE)
                )
            } else {
                @Suppress("DEPRECATION")
                val v = getSystemService(VIBRATOR_SERVICE) as? Vibrator
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    v?.vibrate(VibrationEffect.createOneShot(45, VibrationEffect.DEFAULT_AMPLITUDE))
                } else {
                    @Suppress("DEPRECATION")
                    v?.vibrate(45)
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun transceiveIso(isoDep: IsoDep, apduHex: String): ByteArray {
        return try {
            if (!isoDep.isConnected) return byteArrayOf()
            val cmd = hexToBytes(apduHex)
            var res = isoDep.transceive(cmd)
            if (res.size >= 2) {
                val sw1 = res[res.size - 2].toInt() and 0xFF
                val sw2 = res[res.size - 1].toInt() and 0xFF
                if (sw1 == 0x61) {
                    val getResp = byteArrayOf(0x00, 0xC0.toByte(), 0x00, 0x00, sw2.toByte())
                    res = isoDep.transceive(getResp)
                } else if (sw1 == 0x6C && cmd.size >= 5) {
                    val retry = cmd.copyOf()
                    retry[retry.size - 1] = sw2.toByte()
                    res = isoDep.transceive(retry)
                }
            }
            res
        } catch (_: Exception) {
            byteArrayOf()
        }
    }

    private fun selectAidSmart(isoDep: IsoDep, aidHex: String): ByteArray {
        val lc = "%02X".format(aidHex.length / 2)
        val cmds = listOf(
            "00A40400$lc${aidHex}00",
            "00A40400$lc$aidHex",
            "00A4040C$lc$aidHex"
        )
        for (c in cmds) {
            val res = transceiveIso(isoDep, c)
            if (isIsoSuccess(res)) return res
        }
        return byteArrayOf()
    }

    private fun isValidLuhn(digits: String): Boolean {
        if (digits.length != 16 || !digits.all { it.isDigit() }) return false
        var sum = 0
        var alt = false
        for (i in digits.length - 1 downTo 0) {
            var n = digits[i] - '0'
            if (alt) {
                n *= 2
                if (n > 9) n -= 9
            }
            sum += n
            alt = !alt
        }
        return sum % 10 == 0
    }

    private fun extractPanFromDigitSource(source: String): String {
        val knownBinRegex = Regex("(99\\d{14}|6032\\d{12}|5198\\d{12}|5379\\d{12}|7546\\d{12}|0148\\d{12}|5050\\d{12}|6274\\d{12})")
        for (m in knownBinRegex.findAll(source)) {
            val v = m.value
            if (v.startsWith("99") || isValidLuhn(v)) {
                return v.chunked(4).joinToString(" ")
            }
        }
        val genericRegex = Regex("[4569]\\d{15}")
        for (m in genericRegex.findAll(source)) {
            val v = m.value
            if (isValidLuhn(v)) {
                return v.chunked(4).joinToString(" ")
            }
        }
        return ""
    }

    private fun extractPanFromBytes(data: ByteArray): String {
        if (data.isEmpty()) return ""
        val hex = bytesToHex(data)
        val bcdPan = extractPanFromDigitSource(hex)
        if (bcdPan.isNotEmpty()) return bcdPan

        val ascii = buildString {
            for (b in data) {
                val c = b.toInt() and 0xFF
                if (c in 0x30..0x39) append(c.toChar()) else append(' ')
            }
        }
        val asciiPan = extractPanFromDigitSource(ascii)
        if (asciiPan.isNotEmpty()) return asciiPan

        for (i in 0 until data.size - 9) {
            val tag = data[i].toInt() and 0xFF
            val len = data[i + 1].toInt() and 0xFF
            if ((tag == 0x5A || tag == 0x57) && len in 8..10 && i + 2 + len <= data.size) {
                val subHex = bytesToHex(data.copyOfRange(i + 2, i + 2 + len))
                val digitsOnly = subHex.takeWhile { it.isDigit() }
                if (digitsOnly.length >= 16) {
                    return digitsOnly.take(16).chunked(4).joinToString(" ")
                }
            }
        }
        return ""
    }

    private fun extractTlvAids(data: ByteArray, found: LinkedHashSet<String>): Int {
        var sfiDir = -1
        var i = 0
        while (i < data.size - 2) {
            val tagByte = data[i].toInt() and 0xFF
            if (tagByte == 0x4F || tagByte == 0x84) {
                val len = data[i + 1].toInt() and 0xFF
                if (len in 5..16 && i + 2 + len <= data.size) {
                    val aidHex = bytesToHex(data.copyOfRange(i + 2, i + 2 + len))
                    if (!aidHex.startsWith("31504159") &&
                        !aidHex.startsWith("32504159") &&
                        aidHex != "A000000003000000"
                    ) {
                        found.add(aidHex)
                    }
                    i += 2 + len
                    continue
                }
            } else if (tagByte == 0x88 && (data[i + 1].toInt() and 0xFF) == 1 && i + 2 < data.size) {
                sfiDir = data[i + 2].toInt() and 0x1F
                i += 3
                continue
            }
            i++
        }
        return sfiDir
    }

    private fun discoverFastAppletAids(isoDep: IsoDep): List<String> {
        val found = LinkedHashSet<String>()

        // PPSE & PSE
        for (cmd in listOf("00A404000E325041592E5359532E444446303100", "00A404000E315041592E5359532E444446303100")) {
            val res = transceiveIso(isoDep, cmd)
            if (isIsoSuccess(res) && res.size > 4) {
                val sfi = extractTlvAids(res.copyOfRange(0, res.size - 2), found)
                if (sfi in 1..30) {
                    val p2 = "%02X".format((sfi shl 3) or 4)
                    for (rec in 1..5) {
                        val recRes = transceiveIso(isoDep, "00B2%02X${p2}00".format(rec))
                        if (!isIsoSuccess(recRes)) break
                        if (recRes.size > 4) extractTlvAids(recRes.copyOfRange(0, recRes.size - 2), found)
                    }
                }
            }
        }

        // Next-occurrence enumeration khusus prefix lokal Indonesia (cepat <30ms)
        for (pref in listOf("A000000602", "A000444B49", "D360", "A000000614", "D156", "A000000003")) {
            val lc = "%02X".format(pref.length / 2)
            var res = transceiveIso(isoDep, "00A40400$lc$pref")
            var guard = 0
            while (isIsoSuccess(res) && guard < 6) {
                if (res.size > 4) extractTlvAids(res.copyOfRange(0, res.size - 2), found)
                res = transceiveIso(isoDep, "00A40402$lc$pref")
                guard++
            }
        }

        return found.toList()
    }

    private fun parseBcdAmount(body: ByteArray, startIdx: Int): Long {
        if (startIdx + 6 > body.size) return -1L
        val bcdStr = bytesToHex(body.copyOfRange(startIdx, startIdx + 6))
        if (!bcdStr.all { it.isDigit() }) return -1L
        val raw = bcdStr.toLongOrNull() ?: return -1L
        val rupiah = raw / 100L
        return if (rupiah in 0..20_000_000L) rupiah else -1L
    }

    private fun isLimitConstant(v: Long): Boolean {
        return v == 1_000_000L || v == 2_000_000L || v == 5_000_000L || v == 10_000_000L
    }

    private fun normalizePurseValue(raw: Long): Long {
        if (raw < 0) return -1L
        if (raw > 2_500_000L && raw % 100L == 0L) {
            val rupiah = raw / 100L
            if (rupiah in 1..20_000_000L && !isLimitConstant(rupiah)) return rupiah
        }
        if (raw in 0..2_500_000L && !isLimitConstant(raw)) return raw
        return -1L
    }

    private fun collectFastPurseCandidates(
        isoDep: IsoDep,
        candidates: MutableList<PurseCandidate>,
        currentPan: String
    ): String {
        var foundPan = currentPan

        fun addCandidate(amount: Long, source: String, baseScore: Int) {
            if (amount !in 0..20_000_000L || isLimitConstant(amount)) return
            val bonus = when {
                amount > 0 && amount % 500L == 0L -> 25
                amount > 0 && amount % 100L == 0L -> 15
                amount == 0L -> -30
                else -> 0
            }
            val finalScore = baseScore + bonus
            if (candidates.none { it.amount == amount && it.source == source }) {
                candidates.add(PurseCandidate(amount, source, finalScore))
            }
        }

        // 1. Perintah Saldo Resmi (805C, 00B3, 9F79, 9032)
        for (cmd in listOf("805C000204", "805C000104", "805C000004")) {
            val res = transceiveIso(isoDep, cmd)
            if (isIsoSuccess(res) && res.size >= 6) {
                val be = normalizePurseValue(parseBigEndian(res, 0, 4))
                val le = normalizePurseValue(parseLittleEndian(res, 0, 4))
                if (be >= 0) addCandidate(be, "805C-BE", 200)
                if (le >= 0) addCandidate(le, "805C-LE", 180)
            }
        }

        for (cmd in listOf("00B300003F", "00B3000004")) {
            val res = transceiveIso(isoDep, cmd)
            if (isIsoSuccess(res) && res.size >= 6) {
                val le = normalizePurseValue(parseLittleEndian(res, 0, 4))
                if (le >= 0) addCandidate(le, "00B3-LE", 200)
            }
        }

        for (cmd in listOf("80CA9F7900", "80CA9F7909")) {
            val res = transceiveIso(isoDep, cmd)
            if (isIsoSuccess(res) && res.size >= 8) {
                val body = res.copyOfRange(0, res.size - 2)
                val offset = if (body.size >= 9 && (body[0].toInt() and 0xFF) == 0x9F) 3 else 0
                val bal = parseBcdAmount(body, offset)
                if (bal >= 0) addCandidate(bal, "9F79-BCD", 200)
            }
        }

        // 2. Binary SFI inti (1..10 & 21..22 untuk nomor kartu) - super cepat
        for (sfi in listOf(1, 2, 3, 4, 5, 6, 7, 8, 21, 22)) {
            val p1 = "%02X".format(0x80 or sfi)
            val res = transceiveIso(isoDep, "00B0${p1}0000")
            if (isIsoSuccess(res) && res.size >= 6) {
                val body = res.copyOfRange(0, res.size - 2)
                if (foundPan.isEmpty()) {
                    val pan = extractPanFromBytes(body)
                    if (pan.isNotEmpty()) foundPan = pan
                }
                if (sfi == 21 || sfi == 22) continue
                if (body.size in 4..24) {
                    for (off in 0..(body.size - 4)) {
                        val be4 = normalizePurseValue(parseBigEndian(body, off, 4))
                        val le4 = normalizePurseValue(parseLittleEndian(body, off, 4))
                        val align = if (off == 0 || off == 4) 12 else 0
                        if (be4 >= 0) addCandidate(be4, "B0-SFI$sfi@$off-BE", 110 + align)
                        if (le4 >= 0) addCandidate(le4, "B0-SFI$sfi@$off-LE", 110 + align)
                    }
                }
            }
        }

        // 3. Single-Record Purse SFI 1..8
        for (sfi in 1..8) {
            val p2 = "%02X".format((sfi shl 3) or 4)
            val rec1 = transceiveIso(isoDep, "00B201${p2}00")
            if (!isIsoSuccess(rec1) || rec1.size < 6) continue

            val body1 = rec1.copyOfRange(0, rec1.size - 2)
            if (foundPan.isEmpty()) {
                val pan = extractPanFromBytes(body1)
                if (pan.isNotEmpty()) foundPan = pan
            }

            val rec2 = transceiveIso(isoDep, "00B202${p2}00")
            if (isIsoSuccess(rec2)) continue

            if (body1.size in 4..24) {
                for (off in 0..(body1.size - 4)) {
                    val be4 = normalizePurseValue(parseBigEndian(body1, off, 4))
                    val le4 = normalizePurseValue(parseLittleEndian(body1, off, 4))
                    if (be4 >= 0) addCandidate(be4, "B2-SFI$sfi@$off-BE", 105)
                    if (le4 >= 0) addCandidate(le4, "B2-SFI$sfi@$off-LE", 105)
                }
            }
        }

        return foundPan
    }

    private fun processCardTag(tag: Tag) {
        val uidHex = tag.id.joinToString(":") { "%02X".format(it) }
        val uidCompact = tag.id.joinToString("") { "%02X".format(it) }
        val cleanTechs = tag.techList.map { it.substringAfterLast('.') }.distinct()
        val shortTechLabel = cleanTechs.take(2).joinToString(" • ")

        var issuerKey = "jakcard"
        var cardName = "JakCard Bank DKI"
        var bankName = "Bank DKI Jakarta"
        var cardNumber = ""
        var balance: Long = -1L
        var balanceEncrypted = false
        var lockLabel = "Terenkripsi Bank"
        var statusNote = "Chip NFC terdeteksi"

        if (MifareClassic.get(tag) != null) {
            val mfcResult = tryReadMifareData(tag)
            if (mfcResult.second.isNotEmpty()) cardNumber = mfcResult.second
            if (mfcResult.first >= 0) {
                balance = mfcResult.first
                statusNote = "JakCard Bank DKI Terverifikasi"
            }
        }

        val isoDep = IsoDep.get(tag)
        val nfcF = NfcF.get(tag)

        if (isoDep != null) {
            try {
                isoDep.connect()
                isoDep.timeout = 2500

                val histHex = isoDep.historicalBytes?.let { bytesToHex(it) } ?: ""
                val hiLayerHex = isoDep.hiLayerResponse?.let { bytesToHex(it) } ?: ""
                val atrCombined = histHex + hiLayerHex

                val panFromAtr = extractPanFromDigitSource(atrCombined)
                if (panFromAtr.isNotEmpty()) cardNumber = panFromAtr

                if (atrCombined.contains("424341") ||
                    atrCombined.contains("466C617A7A", ignoreCase = true) ||
                    atrCombined.contains("80318066B084")
                ) {
                    issuerKey = "flazz"
                    cardName = "BCA Flazz"
                    bankName = "Bank Central Asia"
                }

                // 1. MANDIRI e-MONEY
                if (balance < 0) {
                    val resEmoney = transceiveIso(isoDep, "00A40400080000000000000001")
                    if (isIsoSuccess(resEmoney)) {
                        issuerKey = "emoney"
                        cardName = "Mandiri e-Money"
                        bankName = "Bank Mandiri"
                        statusNote = "Mandiri e-Money Terverifikasi"

                        val infoRes = transceiveIso(isoDep, "00B2010C3F")
                        if (isIsoSuccess(infoRes) && infoRes.size >= 10) {
                            val rawNum = bytesToHex(infoRes.copyOfRange(0, 8))
                            if (rawNum.all { it.isDigit() }) {
                                cardNumber = rawNum.chunked(4).joinToString(" ")
                            }
                        }
                        val balRes = transceiveIso(isoDep, "00B300003F")
                        if (isIsoSuccess(balRes) && balRes.size >= 6) {
                            balance = parseLittleEndian(balRes, 0, 4)
                        }
                    }
                }

                // 2. BNI TAPCASH
                if (balance < 0) {
                    for (sel in listOf("00A4040008A000424E49100001", "905A00000301001000")) {
                        val res = transceiveIso(isoDep, sel)
                        if (isIsoSuccess(res) || isDesfireSuccess(res)) {
                            issuerKey = "tapcash"
                            cardName = "BNI TapCash"
                            bankName = "Bank Negara Indonesia"
                            statusNote = "BNI TapCash Terverifikasi"

                            val balRes = transceiveIso(isoDep, "9032030000")
                            if ((isIsoSuccess(balRes) || isDesfireSuccess(balRes)) && balRes.size >= 6) {
                                balance = parseBigEndian(balRes, 0, 4)
                                if (balRes.size >= 18) {
                                    val num = extractPanFromBytes(balRes.copyOfRange(8, 16))
                                    if (num.isNotEmpty()) cardNumber = num
                                }
                            }
                            break
                        }
                    }
                }

                // 3. BRI BRIZZI
                if (balance < 0 && issuerKey != "tapcash") {
                    for (appHex in listOf("010000", "000001")) {
                        val res = transceiveIso(isoDep, "905A000003${appHex}00")
                        if (isDesfireSuccess(res)) {
                            issuerKey = "brizzi"
                            cardName = "BRI Brizzi"
                            bankName = "Bank Rakyat Indonesia"
                            statusNote = "BRI Brizzi Terverifikasi"

                            val infoRes = transceiveIso(isoDep, "90BD0000070000000017000000")
                            if (isDesfireSuccess(infoRes) && infoRes.size >= 13) {
                                val num = extractPanFromBytes(infoRes.copyOfRange(3, 11))
                                if (num.isNotEmpty()) cardNumber = num
                            }
                            for (fileId in listOf("01", "00")) {
                                val valRes = transceiveIso(isoDep, "906C000001${fileId}00")
                                if (isDesfireSuccess(valRes) && valRes.size >= 6) {
                                    balance = parseLittleEndian(valRes, 0, 4)
                                    break
                                }
                            }
                            break
                        }
                    }
                }

                // 4. JAKCARD / NSICCS / FLAZZ
                if (balance < 0) {
                    val candidates = mutableListOf<PurseCandidate>()
                    var scannedPan = collectFastPurseCandidates(isoDep, candidates, cardNumber)

                    if (candidates.none { it.score >= 180 }) {
                        val discoveredAids = discoverFastAppletAids(isoDep)
                        val knownAids = listOf(
                            "A0000006021010", "A0000006022020", "A0000006020100",
                            "A000444B49100001", "A000444B49000001",
                            "A00000000386980701", "D3600000010000",
                            "A0000006140401", "D15600000101",
                            "A0000000180F0000018001", "A000000018434001000001"
                        )
                        val allAids = (discoveredAids + knownAids).distinct()
                        for (aid in allAids) {
                            val selRes = selectAidSmart(isoDep, aid)
                            if (isIsoSuccess(selRes)) {
                                if (aid.startsWith("A000000018")) {
                                    issuerKey = "flazz"
                                    cardName = "BCA Flazz"
                                    bankName = "Bank Central Asia"
                                }
                                if (scannedPan.isEmpty() && selRes.size > 4) {
                                    scannedPan = extractPanFromBytes(selRes.copyOfRange(0, selRes.size - 2))
                                }
                                scannedPan = collectFastPurseCandidates(isoDep, candidates, scannedPan)
                                if (candidates.any { it.score >= 180 }) break
                            }
                        }
                    }

                    if (scannedPan.isNotEmpty()) cardNumber = scannedPan

                    if (candidates.isNotEmpty()) {
                        val best = candidates.maxByOrNull { it.score }!!
                        balance = best.amount
                        statusNote = "$cardName Terverifikasi"
                    }
                }

                if (cardNumber.startsWith("99")) {
                    issuerKey = "jakcard"
                    cardName = "JakCard Bank DKI"
                    bankName = "Bank DKI Jakarta"
                }

                isoDep.close()
            } catch (_: Exception) {
                try { isoDep.close() } catch (_: Exception) {}
                statusNote = "Koneksi terputus — tempelkan kartu 1 detik"
            }

            if (balance < 0) {
                balanceEncrypted = true
                lockLabel = if (issuerKey == "flazz") "Terenkripsi SAM BCA" else "Terenkripsi SAM DKI"
                statusNote = "$cardName terdeteksi. Saldo dikunci enkripsi SAM penerbit."
            }
        } else if (nfcF != null) {
            issuerKey = "kmt"
            cardName = "KMT KAI Commuter"
            bankName = "PT Kereta Commuter Indonesia"
            cardNumber = uidCompact.chunked(4).joinToString(" ")
            statusNote = "Kartu Multi Trip (FeliCa) terdeteksi"

            try {
                nfcF.connect()
                nfcF.timeout = 2500
                var idm = tag.id
                val pollCmd = byteArrayOf(0x06, 0x00, 0xFF.toByte(), 0xFF.toByte(), 0x00, 0x00)
                val pollRes = nfcF.transceive(pollCmd)
                if (pollRes.size >= 10 && pollRes[1] == 0x01.toByte()) {
                    idm = pollRes.copyOfRange(2, 10)
                }
                if (idm.size == 8) {
                    for (svc in listOf(byteArrayOf(0x0F, 0x09), byteArrayOf(0x8B.toByte(), 0x00), byteArrayOf(0x0B, 0x10))) {
                        val readCmd = ByteArray(16)
                        readCmd[0] = 16
                        readCmd[1] = 0x06
                        System.arraycopy(idm, 0, readCmd, 2, 8)
                        readCmd[10] = 0x01
                        readCmd[11] = svc[0]
                        readCmd[12] = svc[1]
                        readCmd[13] = 0x01
                        readCmd[14] = 0x80.toByte()
                        readCmd[15] = 0x00
                        val felicaRes = nfcF.transceive(readCmd)
                        if (felicaRes.size >= 17 && felicaRes[10] == 0x00.toByte() && felicaRes[11] == 0x00.toByte()) {
                            val candidate = parseLittleEndian(felicaRes, 13, 4)
                            if (candidate in 0..20_000_000L) {
                                balance = candidate
                                statusNote = "KMT KAI Commuter Terverifikasi"
                                break
                            }
                        }
                    }
                }
                nfcF.close()
            } catch (_: Exception) {
                try { nfcF.close() } catch (_: Exception) {}
            }
        } else if (balance < 0 && MifareClassic.get(tag) != null) {
            issuerKey = "jakcard"
            cardName = "JakCard Bank DKI"
            bankName = "Bank DKI Jakarta"
            balanceEncrypted = true
            lockLabel = "Terenkripsi SAM DKI"
            statusNote = "JakCard Bank DKI terdeteksi. Sektor saldo dikunci SAM penerbit."
        }

        val payload = JSONObject().apply {
            put("uid", uidHex)
            put("issuerKey", issuerKey)
            put("cardName", cardName)
            put("bankName", bankName)
            put("cardNumber", cardNumber)
            put("balance", balance)
            put("balanceEncrypted", balanceEncrypted)
            put("lockLabel", lockLabel)
            put("techList", shortTechLabel.ifEmpty { "NFC" })
            put("statusNote", statusNote)
        }

        runOnUiThread {
            webView.evaluateJavascript(
                "window.onNativeCardScanned && window.onNativeCardScanned($payload);",
                null
            )
        }
    }

    private fun tryReadMifareData(tag: Tag): Pair<Long, String> {
        val mfc = MifareClassic.get(tag) ?: return Pair(-1L, "")
        var foundBalance = -1L
        var foundCardNum = ""

        val keys = listOf(
            MifareClassic.KEY_DEFAULT,
            MifareClassic.KEY_NFC_FORUM,
            MifareClassic.KEY_MIFARE_APPLICATION_DIRECTORY,
            byteArrayOf(0x00, 0x00, 0x00, 0x00, 0x00, 0x00),
            byteArrayOf(0xB0.toByte(), 0xB1.toByte(), 0xB2.toByte(), 0xB3.toByte(), 0xB4.toByte(), 0xB5.toByte()),
            byteArrayOf(0x4D, 0x3A, 0x99.toByte(), 0xC3.toByte(), 0x51, 0xDD.toByte()),
            byteArrayOf(0x1A, 0x98.toByte(), 0x2C, 0x7E, 0x45, 0x9A.toByte()),
            byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte(), 0xEE.toByte(), 0xFF.toByte())
        )

        try {
            mfc.connect()
            val maxSector = minOf(mfc.sectorCount, 8)
            for (sector in 0 until maxSector) {
                var authed = false
                for (key in keys) {
                    if (mfc.authenticateSectorWithKeyA(sector, key) ||
                        mfc.authenticateSectorWithKeyB(sector, key)
                    ) {
                        authed = true
                        break
                    }
                }
                if (authed) {
                    val firstBlock = mfc.sectorToBlock(sector)
                    val blockCount = mfc.getBlockCountInSector(sector)
                    for (b in 0 until (blockCount - 1)) {
                        val blockIdx = firstBlock + b
                        if (blockIdx == 0) continue
                        val data = mfc.readBlock(blockIdx)
                        if (data.size == 16) {
                            if (foundCardNum.isEmpty()) {
                                val num = extractPanFromBytes(data)
                                if (num.isNotEmpty()) foundCardNum = num
                            }
                            if (foundBalance < 0 && isValidMifareValueBlock(data)) {
                                val value = parseLittleEndian(data, 0, 4)
                                if (value in 0..20_000_000L) foundBalance = value
                            }
                        }
                    }
                }
            }
            mfc.close()
        } catch (_: Exception) {
            try { mfc.close() } catch (_: Exception) {}
        }
        return Pair(foundBalance, foundCardNum)
    }

    private fun isValidMifareValueBlock(b: ByteArray): Boolean {
        for (i in 0..3) {
            val v = b[i].toInt() and 0xFF
            val inv = b[i + 4].toInt() and 0xFF
            val dup = b[i + 8].toInt() and 0xFF
            if (v != dup || (v xor 0xFF) != inv) return false
        }
        return true
    }

    private fun isIsoSuccess(response: ByteArray): Boolean {
        if (response.size < 2) return false
        val sw1 = response[response.size - 2].toInt() and 0xFF
        val sw2 = response[response.size - 1].toInt() and 0xFF
        return sw1 == 0x90 && sw2 == 0x00
    }

    private fun isDesfireSuccess(response: ByteArray): Boolean {
        if (response.size < 2) return false
        val sw1 = response[response.size - 2].toInt() and 0xFF
        val sw2 = response[response.size - 1].toInt() and 0xFF
        return sw1 == 0x91 && sw2 == 0x00
    }

    private fun parseLittleEndian(data: ByteArray, offset: Int, len: Int): Long {
        var result = 0L
        for (i in 0 until len) {
            result = result or ((data[offset + i].toLong() and 0xFF) shl (8 * i))
        }
        return result
    }

    private fun parseBigEndian(data: ByteArray, offset: Int, len: Int): Long {
        var result = 0L
        for (i in 0 until len) {
            result = (result shl 8) or (data[offset + i].toLong() and 0xFF)
        }
        return result
    }

    private fun hexToBytes(hex: String): ByteArray {
        val len = hex.length
        val data = ByteArray(len / 2)
        var i = 0
        while (i < len) {
            data[i / 2] = ((Character.digit(hex[i], 16) shl 4) +
                    Character.digit(hex[i + 1], 16)).toByte()
            i += 2
        }
        return data
    }

    private fun bytesToHex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02X".format(it) }

    inner class NativeNfcBridge {
        @JavascriptInterface
        fun isNfcAvailable(): Boolean = nfcAdapter != null

        @JavascriptInterface
        fun isNfcEnabled(): Boolean = nfcAdapter?.isEnabled == true

        @JavascriptInterface
        fun setVoiceReaderEnabled(enabled: Boolean) {
            voiceReaderEnabled = enabled
            if (!enabled) {
                runOnUiThread {
                    try { tts?.stop() } catch (_: Exception) {}
                }
            }
        }

        @JavascriptInterface
        fun isVoiceReaderEnabled(): Boolean = voiceReaderEnabled

        @JavascriptInterface
        fun speakText(text: String) {
            if (!voiceReaderEnabled || text.isBlank()) return
            runOnUiThread {
                if (ttsReady) {
                    tts?.speak(
                        text,
                        TextToSpeech.QUEUE_FLUSH,
                        null,
                        "KUE_TTS_${System.currentTimeMillis()}"
                    )
                }
            }
        }

        @JavascriptInterface
        fun stopSpeaking() {
            runOnUiThread {
                try { tts?.stop() } catch (_: Exception) {}
            }
        }

        @JavascriptInterface
        fun setLightTheme(isLight: Boolean) {
            runOnUiThread {
                rootContainer.setBackgroundColor(
                    Color.parseColor(if (isLight) "#eef2f9" else "#070b14")
                )
                WindowInsetsControllerCompat(window, window.decorView)
                    .isAppearanceLightStatusBars = isLight
            }
        }
    }
}
