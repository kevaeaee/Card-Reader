package com.kue.nfcreader

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.graphics.Color
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.tech.IsoDep
import android.nfc.tech.MifareClassic
import android.nfc.tech.NfcF
import android.os.Build
import android.os.Bundle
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

class MainActivity : AppCompatActivity() {

    private lateinit var rootContainer: FrameLayout
    private lateinit var webView: WebView
    private var nfcAdapter: NfcAdapter? = null
    private var pendingIntent: PendingIntent? = null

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
        val nfcIntent = Intent(this, javaClass).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.getActivity(this, 0, nfcIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
        } else {
            PendingIntent.getActivity(this, 0, nfcIntent, PendingIntent.FLAG_UPDATE_CURRENT)
        }
        pendingIntent = flags

        intent?.let { handleNfcIntent(it) }
    }

    override fun onResume() {
        super.onResume()
        updateForegroundDispatch()
    }

    override fun onPause() {
        super.onPause()
        try {
            nfcAdapter?.disableForegroundDispatch(this)
        } catch (_: Exception) {
        }
    }

    override fun onDestroy() {
        try {
            tts?.stop()
            tts?.shutdown()
        } catch (_: Exception) {
        }
        super.onDestroy()
    }

    private fun updateForegroundDispatch() {
        val adapter = nfcAdapter ?: return
        try {
            if (adapter.isEnabled) {
                adapter.enableForegroundDispatch(this, pendingIntent, null, null)
            } else {
                adapter.disableForegroundDispatch(this)
            }
        } catch (_: Exception) {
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
            tag?.let { processCardTag(it) }
        }
    }

    private fun transceiveIso(isoDep: IsoDep, apduHex: String): ByteArray {
        return try {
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

    private fun extractPanFromHex(hex: String): String {
        val panRegex = Regex("(9901|9902|9903|9904|9888|5198|6032|7546|0148|5050|6274)\\d{12}")
        val match = panRegex.find(hex)
        return match?.value?.chunked(4)?.joinToString(" ") ?: ""
    }

    private fun extractPanFromBytes(data: ByteArray): String {
        if (data.isEmpty()) return ""
        // 1. Cek format Packed BCD
        val hex = bytesToHex(data)
        val bcdMatch = extractPanFromHex(hex)
        if (bcdMatch.isNotEmpty()) return bcdMatch

        // 2. Cek format ASCII string (beberapa kartu menyimpan PAN sebagai karakter ASCII '0'..'9')
        val asciiDigits = buildString {
            for (b in data) {
                val c = b.toInt() and 0xFF
                if (c in 0x30..0x39) append(c.toChar()) else append(' ')
            }
        }
        val asciiMatch = extractPanFromHex(asciiDigits)
        if (asciiMatch.isNotEmpty()) return asciiMatch

        // 3. Cek EMV Tag 5A (Application PAN) atau Tag 57 (Track 2)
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

    private fun scanCardNumberFromIso(isoDep: IsoDep): String {
        // Baca SFI 21 (0x95), SFI 22 (0x96), SFI 1..5, dan Record 1..3 untuk menemukan PAN 16-digit
        val readCmds = listOf(
            "00B0950000", "00B0960000", "00B0810000", "00B0820000",
            "00B2010C3F", "00B2010C00", "00B2010400", "00B2011400", "00B2020C00", "00B2011C00"
        )
        for (cmd in readCmds) {
            val res = transceiveIso(isoDep, cmd)
            if (isIsoSuccess(res) && res.size >= 10) {
                val pan = extractPanFromBytes(res.copyOfRange(0, res.size - 2))
                if (pan.isNotEmpty()) return pan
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

    private fun discoverAllAppletAids(isoDep: IsoDep): List<String> {
        val found = LinkedHashSet<String>()

        val dirCmds = listOf(
            "00A404000E325041592E5359532E444446303100",
            "00A404000E325041592E5359532E4444463031",
            "00A404000E315041592E5359532E444446303100",
            "00A404000E315041592E5359532E4444463031"
        )
        for (cmd in dirCmds) {
            val res = transceiveIso(isoDep, cmd)
            if (isIsoSuccess(res) && res.size > 4) {
                val sfi = extractTlvAids(res.copyOfRange(0, res.size - 2), found)
                if (sfi in 1..30) {
                    val p2 = "%02X".format((sfi shl 3) or 4)
                    for (rec in 1..6) {
                        val recRes = transceiveIso(isoDep, "00B2%02X${p2}00".format(rec))
                        if (!isIsoSuccess(recRes)) break
                        if (recRes.size > 4) {
                            extractTlvAids(recRes.copyOfRange(0, recRes.size - 2), found)
                        }
                    }
                }
            }
        }

        if (isIsoSuccess(transceiveIso(isoDep, "00A40000023F00"))) {
            if (isIsoSuccess(transceiveIso(isoDep, "00A40000022F00")) ||
                isIsoSuccess(transceiveIso(isoDep, "00A4020C022F00"))
            ) {
                for (rec in 1..6) {
                    val recRes = transceiveIso(isoDep, "00B2%02X0400".format(rec))
                    if (!isIsoSuccess(recRes)) break
                    if (recRes.size > 4) {
                        extractTlvAids(recRes.copyOfRange(0, recRes.size - 2), found)
                    }
                }
            }
        }

        val prefixes = listOf(
            "D156", "A000444B49", "D360", "A000000614", "A000000003", "A000000333"
        )
        for (pref in prefixes) {
            val lc = "%02X".format(pref.length / 2)
            var res = transceiveIso(isoDep, "00A40400$lc$pref")
            var guard = 0
            while (isIsoSuccess(res) && guard < 10) {
                if (res.size > 4) {
                    extractTlvAids(res.copyOfRange(0, res.size - 2), found)
                }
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

    /**
     * HANYA memanggil perintah saldo e-Purse resmi (tanpa menebak offset byte file umum).
     */
    private fun queryOfficialPurseBalance(isoDep: IsoDep): Long {
        // 1. PBOC / ISO e-Purse GET BALANCE (80 5C) -> 4-byte Big-Endian
        for (cmd in listOf("805C000204", "805C000104", "805C000200", "805C000100")) {
            val res = transceiveIso(isoDep, cmd)
            if (isIsoSuccess(res) && res.size >= 6) {
                val rawBe = parseBigEndian(res, 0, 4)
                // Jika unit PBOC masih dalam sen/fen (> 2 juta dan kelipatan 100), konversi ke Rupiah
                if (rawBe > 2_000_000L && rawBe % 100L == 0L) {
                    val rupiah = rawBe / 100L
                    if (rupiah in 0..20_000_000L) return rupiah
                }
                if (rawBe in 0..20_000_000L) return rawBe
            }
        }

        // 2. ISO / Mandiri READ BALANCE (00 B3) -> 4-byte Little-Endian
        for (cmd in listOf("00B300003F", "00B3000004", "00B3000000")) {
            val res = transceiveIso(isoDep, cmd)
            if (isIsoSuccess(res) && res.size >= 6) {
                val rawLe = parseLittleEndian(res, 0, 4)
                if (rawLe in 0..20_000_000L) return rawLe
            }
        }

        // 3. EMV / NSICCS Offline Balance (GET DATA 9F79)
        for (cmd in listOf("80CA9F7900", "80CA9F7909", "00CA9F7900")) {
            val res = transceiveIso(isoDep, cmd)
            if (isIsoSuccess(res) && res.size >= 8) {
                val body = res.copyOfRange(0, res.size - 2)
                val offset = if (body.size >= 9 && (body[0].toInt() and 0xFF) == 0x9F) 3 else 0
                val bal = parseBcdAmount(body, offset)
                if (bal >= 0) return bal
            }
        }

        return -1L
    }

    private fun processCardTag(tag: Tag) {
        val uidHex = tag.id.joinToString(":") { "%02X".format(it) }
        val uidCompact = tag.id.joinToString("") { "%02X".format(it) }
        val cleanTechs = tag.techList.map { it.substringAfterLast('.') }.distinct()
        val shortTechLabel = cleanTechs.take(2).joinToString(" • ")

        var issuerKey = "jakcard"
        var cardName = "Kartu Uang Elektronik"
        var bankName = "Smartcard ISO-14443"
        var cardNumber = ""
        var balance: Long = -1L
        var balanceEncrypted = false
        var lockLabel = "Terenkripsi Bank"
        var statusNote = "Chip NFC terdeteksi"

        // 1. MIFARE Classic (Layer 3)
        if (MifareClassic.get(tag) != null) {
            val mfcResult = tryReadMifareData(tag)
            if (mfcResult.second.isNotEmpty()) cardNumber = mfcResult.second
            if (mfcResult.first >= 0) {
                balance = mfcResult.first
                issuerKey = "jakcard"
                cardName = "JakCard Bank DKI"
                bankName = "Bank DKI Jakarta"
                statusNote = "JakCard Bank DKI Terverifikasi"
            }
        }

        val isoDep = IsoDep.get(tag)
        val nfcF = NfcF.get(tag)

        // 2. ISO-14443-4 / IsoDep
        if (isoDep != null) {
            try {
                isoDep.connect()
                isoDep.timeout = 4500

                val histHex = isoDep.historicalBytes?.let { bytesToHex(it) } ?: ""
                val hiLayerHex = isoDep.hiLayerResponse?.let { bytesToHex(it) } ?: ""
                val atrCombined = histHex + hiLayerHex

                val numFromAtr = extractPanFromHex(atrCombined)
                if (numFromAtr.isNotEmpty()) cardNumber = numFromAtr

                if (atrCombined.contains("9901") || atrCombined.contains("9902") ||
                    atrCombined.contains("9903") || atrCombined.contains("00D1") || atrCombined.contains("444B49")
                ) {
                    issuerKey = "jakcard"
                    cardName = "JakCard Bank DKI"
                    bankName = "Bank DKI Jakarta"
                } else if (atrCombined.contains("424341") || atrCombined.contains("466C617A7A", ignoreCase = true) || atrCombined.contains("80318066B084")) {
                    issuerKey = "flazz"
                    cardName = "BCA Flazz"
                    bankName = "Bank Central Asia"
                }

                // A. MANDIRI e-MONEY
                if (balance < 0) {
                    val resEmoney = transceiveIso(isoDep, "00A40400080000000000000001")
                    if (isIsoSuccess(resEmoney)) {
                        issuerKey = "emoney"
                        cardName = "Mandiri e-Money"
                        bankName = "Bank Mandiri"
                        statusNote = "Mandiri e-Money Terverifikasi"

                        for (cmd in listOf("00B2010C3F", "00B2010C00", "00B2010C10")) {
                            val infoRes = transceiveIso(isoDep, cmd)
                            if (isIsoSuccess(infoRes) && infoRes.size >= 10) {
                                val rawNum = bytesToHex(infoRes.copyOfRange(0, 8))
                                if (rawNum.all { it.isDigit() }) {
                                    cardNumber = rawNum.chunked(4).joinToString(" ")
                                    break
                                }
                            }
                        }

                        for (cmd in listOf("00B300003F", "00B3000000", "00B3000004")) {
                            val balRes = transceiveIso(isoDep, cmd)
                            if (isIsoSuccess(balRes) && balRes.size >= 6) {
                                balance = parseLittleEndian(balRes, 0, 4)
                                break
                            }
                        }
                    }
                }

                // B. BNI TAPCASH
                if (balance < 0) {
                    val tapCashSelects = listOf(
                        "00A4040008A000424E49100001",
                        "00A4040008A000424E49999999",
                        "905A00000301001000"
                    )
                    for (sel in tapCashSelects) {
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

                // C. BRI BRIZZI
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
                            for (fileId in listOf("01", "00", "02")) {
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

                // D. JAKCARD BANK DKI / PBOC / NSICCS / FLAZZ (Hanya Perintah Saldo Resmi)
                if (balance < 0) {
                    if (cardNumber.isEmpty()) cardNumber = scanCardNumberFromIso(isoDep)
                    balance = queryOfficialPurseBalance(isoDep)
                }

                if (balance < 0) {
                    val discoveredAids = discoverAllAppletAids(isoDep)
                    val knownAids = listOf(
                        "A00000000386980701", "A00000000386980702",
                        "D15600000101", "D156000001", "D15600000401", "D156000101",
                        "A000444B49100001", "A000444B49000001", "A000444B49010001",
                        "D3600000010000", "D3600000010001",
                        "A0000006140401", "A0000006140402", "A0000006140101",
                        "A0000000180F0000018001", "A000000018434001000001"
                    )

                    val allAids = (discoveredAids + knownAids).distinct()
                    for (aid in allAids) {
                        val lc = "%02X".format(aid.length / 2)
                        var selRes = transceiveIso(isoDep, "00A40400$lc$aid")
                        if (!isIsoSuccess(selRes)) {
                            selRes = transceiveIso(isoDep, "00A4040C$lc$aid")
                        }
                        if (isIsoSuccess(selRes)) {
                            if (aid.startsWith("A000000018")) {
                                issuerKey = "flazz"
                                cardName = "BCA Flazz"
                                bankName = "Bank Central Asia"
                            }
                            if (cardNumber.isEmpty()) cardNumber = scanCardNumberFromIso(isoDep)
                            var bal = queryOfficialPurseBalance(isoDep)
                            if (bal < 0) {
                                transceiveIso(isoDep, "80A8000002830000")
                                if (cardNumber.isEmpty()) cardNumber = scanCardNumberFromIso(isoDep)
                                bal = queryOfficialPurseBalance(isoDep)
                            }
                            if (bal >= 0) {
                                balance = bal
                                statusNote = "$cardName Terverifikasi"
                                break
                            }
                        }
                    }
                }

                if (balance < 0) {
                    val mfCmds = listOf("00A40000023F00", "00A4000C023F00")
                    for (mfCmd in mfCmds) {
                        if (isIsoSuccess(transceiveIso(isoDep, mfCmd))) {
                            if (cardNumber.isEmpty()) cardNumber = scanCardNumberFromIso(isoDep)
                            var bal = queryOfficialPurseBalance(isoDep)
                            if (bal >= 0) {
                                balance = bal
                                statusNote = "$cardName Terverifikasi"
                                break
                            }
                            for (df in listOf("1001", "3F01", "DF01", "2001", "1000", "D101", "00D1")) {
                                transceiveIso(isoDep, mfCmd)
                                if (isIsoSuccess(transceiveIso(isoDep, "00A4000002$df")) ||
                                    isIsoSuccess(transceiveIso(isoDep, "00A4000C02$df"))
                                ) {
                                    if (cardNumber.isEmpty()) cardNumber = scanCardNumberFromIso(isoDep)
                                    bal = queryOfficialPurseBalance(isoDep)
                                    if (bal >= 0) {
                                        balance = bal
                                        statusNote = "$cardName Terverifikasi"
                                        break
                                    }
                                }
                            }
                        }
                        if (balance >= 0) break
                    }
                }

                if (cardNumber.startsWith("9901") || cardNumber.startsWith("9902") || cardNumber.startsWith("9903")) {
                    issuerKey = "jakcard"
                    cardName = "JakCard Bank DKI"
                    bankName = "Bank DKI Jakarta"
                }

                isoDep.close()
            } catch (_: Exception) {
                try { isoDep.close() } catch (_: Exception) {}
                statusNote = "Koneksi terputus — tahan kartu 1 detik di sensor NFC"
            }

            if (balance < 0) {
                balanceEncrypted = true
                lockLabel = if (issuerKey == "flazz") "Terenkripsi SAM BCA" else "Terenkripsi SAM DKI"
                statusNote = "$cardName terdeteksi. Saldo dikunci enkripsi SAM penerbit."
            } else if (statusNote == "Chip NFC terdeteksi") {
                statusNote = "$cardName Terverifikasi"
            }
        } else if (nfcF != null) {
            issuerKey = "kmt"
            cardName = "KMT KAI Commuter"
            bankName = "PT Kereta Commuter Indonesia"
            cardNumber = uidCompact.chunked(4).joinToString(" ")
            statusNote = "Kartu Multi Trip (FeliCa) terdeteksi"

            try {
                nfcF.connect()
                nfcF.timeout = 3500
                var idm = tag.id

                val pollCmd = byteArrayOf(0x06, 0x00, 0xFF.toByte(), 0xFF.toByte(), 0x00, 0x00)
                val pollRes = nfcF.transceive(pollCmd)
                if (pollRes.size >= 10 && pollRes[1] == 0x01.toByte()) {
                    idm = pollRes.copyOfRange(2, 10)
                }

                if (idm.size == 8) {
                    val serviceCodes = listOf(
                        byteArrayOf(0x0F, 0x09),
                        byteArrayOf(0x8B.toByte(), 0x00),
                        byteArrayOf(0x0B, 0x10),
                        byteArrayOf(0x0B, 0x00),
                        byteArrayOf(0x0C, 0x09)
                    )
                    for (svc in serviceCodes) {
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
            byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte(), 0xEE.toByte(), 0xFF.toByte()),
            byteArrayOf(0x71, 0x4C, 0x5C, 0x88.toByte(), 0x6E, 0x97.toByte()),
            byteArrayOf(0x58, 0x7E, 0xE5.toByte(), 0xF9.toByte(), 0x35, 0x0F),
            byteArrayOf(0xA0.toByte(), 0x47, 0x8C.toByte(), 0xC3.toByte(), 0x90.toByte(), 0x91.toByte()),
            byteArrayOf(0x53, 0x3C, 0xB6.toByte(), 0xC7.toByte(), 0x23, 0xF6.toByte()),
            byteArrayOf(0x8F.toByte(), 0xD0.toByte(), 0xA4.toByte(), 0xF2.toByte(), 0x56, 0xE9.toByte()),
            byteArrayOf(0x44, 0x4B, 0x49, 0x4A, 0x41, 0x4B),
            byteArrayOf(0x42, 0x41, 0x4E, 0x4B, 0x44, 0x4B)
        )

        try {
            mfc.connect()
            val maxSector = minOf(mfc.sectorCount, 16)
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
                            // HANYA menerima MIFARE Value Block standar resmi (dengan bit invers & duplikat valid)
                            if (foundBalance < 0 && isValidMifareValueBlock(data)) {
                                val value = parseLittleEndian(data, 0, 4)
                                if (value in 0..20_000_000L) {
                                    foundBalance = value
                                }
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
