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
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        pendingIntent = PendingIntent.getActivity(this, 0, nfcIntent, flags)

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

    private fun extractCardNumberFromHex(hex: String): String {
        val match = Regex("(9902|5198|6032|7546|0148|5050|6274)\\d{12}").find(hex)
        return match?.value?.chunked(4)?.joinToString(" ") ?: ""
    }

    private fun extractCardNumberFromBytes(data: ByteArray): String {
        return extractCardNumberFromHex(bytesToHex(data))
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

        // 1. PPSE & PSE + Record SFI Tag 88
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
                    for (rec in 1..8) {
                        val recRes = transceiveIso(isoDep, "00B2%02X${p2}00".format(rec))
                        if (!isIsoSuccess(recRes)) break
                        if (recRes.size > 4) {
                            extractTlvAids(recRes.copyOfRange(0, recRes.size - 2), found)
                        }
                    }
                }
            }
        }

        // 2. EF.DIR (3F00 -> 2F00)
        if (isIsoSuccess(transceiveIso(isoDep, "00A40000023F00"))) {
            if (isIsoSuccess(transceiveIso(isoDep, "00A40000022F00")) ||
                isIsoSuccess(transceiveIso(isoDep, "00A4020C022F00"))
            ) {
                for (rec in 1..8) {
                    val recRes = transceiveIso(isoDep, "00B2%02X0400".format(rec))
                    if (!isIsoSuccess(recRes)) break
                    if (recRes.size > 4) {
                        extractTlvAids(recRes.copyOfRange(0, recRes.size - 2), found)
                    }
                }
            }
        }

        // 3. Partial RID & Prefix Enumeration (P2=00 First + P2=02 Next)
        val prefixes = listOf(
            "A000444B49", "D360", "A000000614", "A000000003", "A000000004",
            "A000000333", "444B49", "4A414B", "F0444B49", "00000000", "A0", "D3", "F0"
        )
        for (pref in prefixes) {
            val lc = "%02X".format(pref.length / 2)
            var res = transceiveIso(isoDep, "00A40400$lc$pref")
            var guard = 0
            while (isIsoSuccess(res) && guard < 12) {
                if (res.size > 4) {
                    extractTlvAids(res.copyOfRange(0, res.size - 2), found)
                }
                res = transceiveIso(isoDep, "00A40402$lc$pref")
                guard++
            }
        }

        return found.toList()
    }

    private fun tryDynamicDesfireRead(isoDep: IsoDep): Pair<Long, String> {
        var foundNum = ""
        val appsRes = transceiveIso(isoDep, "906A000000")
        if (!isDesfireSuccess(appsRes) && !isDesfireMoreFrames(appsRes)) {
            return Pair(-1L, "")
        }

        val appIds = mutableListOf<String>()
        fun collectApps(raw: ByteArray) {
            if (raw.size < 2) return
            val body = raw.copyOfRange(0, raw.size - 2)
            var idx = 0
            while (idx + 3 <= body.size) {
                appIds.add(bytesToHex(body.copyOfRange(idx, idx + 3)))
                idx += 3
            }
        }

        collectApps(appsRes)
        var frameRes = appsRes
        while (isDesfireMoreFrames(frameRes)) {
            frameRes = transceiveIso(isoDep, "90AF000000")
            collectApps(frameRes)
        }

        for (appHex in appIds) {
            if (appHex == "000000") continue
            val selRes = transceiveIso(isoDep, "905A000003${appHex}00")
            if (!isDesfireSuccess(selRes)) continue

            val filesRes = transceiveIso(isoDep, "906F000000")
            val fileIds = if (isDesfireSuccess(filesRes) && filesRes.size > 2) {
                filesRes.copyOfRange(0, filesRes.size - 2).map { "%02X".format(it) }
            } else {
                listOf("00", "01", "02", "03", "04")
            }

            // Baca nomor kartu dari standard file jika ada
            for (fid in fileIds) {
                val dataRes = transceiveIso(isoDep, "90BD000007${fid}00000018000000")
                if (isDesfireSuccess(dataRes) && dataRes.size >= 10) {
                    val num = extractCardNumberFromBytes(dataRes.copyOfRange(0, dataRes.size - 2))
                    if (num.isNotEmpty()) {
                        foundNum = num
                        break
                    }
                }
            }

            // Coba baca Value File (GetValue 90 6C) pada semua file
            for (fid in fileIds) {
                val valRes = transceiveIso(isoDep, "906C000001${fid}00")
                if (isDesfireSuccess(valRes) && valRes.size >= 6) {
                    val balLe = parseLittleEndian(valRes, 0, 4)
                    val balBe = parseBigEndian(valRes, 0, 4)
                    if (balLe in 0..20_000_000L) return Pair(balLe, foundNum)
                    if (balBe in 0..20_000_000L) return Pair(balBe, foundNum)
                }
            }
        }

        return Pair(-1L, foundNum)
    }

    private fun parseBcdAmount(body: ByteArray, startIdx: Int): Long {
        if (startIdx + 6 > body.size) return -1L
        val bcdStr = bytesToHex(body.copyOfRange(startIdx, startIdx + 6))
        if (!bcdStr.all { it.isDigit() }) return -1L
        val raw = bcdStr.toLongOrNull() ?: return -1L
        val rupiah = raw / 100L
        return if (rupiah in 0..20_000_000L) rupiah else -1L
    }

    private fun tryReadPurseCommands(isoDep: IsoDep): Pair<Long, String> {
        var detectedCardNum = ""

        // 1. SFI Binary & Record untuk nomor kartu
        val infoCmds = listOf(
            "00B0950000", "00B0960000", "00B0810000", "00B0820000", "00B0830000",
            "00B2010C3F", "00B2010C00", "00B2010400", "00B2011400", "00B2020C00", "00B0000018"
        )
        for (cmd in infoCmds) {
            val res = transceiveIso(isoDep, cmd)
            if (isIsoSuccess(res) && res.size >= 10) {
                val num = extractCardNumberFromBytes(res.copyOfRange(0, res.size - 2))
                if (num.isNotEmpty()) {
                    detectedCardNum = num
                    break
                }
            }
        }

        // 2. Read Balance (00 B3 00 00) -> 4-byte Little-Endian
        for (cmd in listOf("00B300003F", "00B3000004", "00B3000000", "00B3010000")) {
            val res = transceiveIso(isoDep, cmd)
            if (isIsoSuccess(res) && res.size >= 6) {
                val bal = parseLittleEndian(res, 0, 4)
                if (bal in 0..20_000_000L) return Pair(bal, detectedCardNum)
            }
        }

        // 3. PBOC / ISO e-Purse Get Balance (80 5C) -> 4-byte Big-Endian
        for (cmd in listOf("805C000204", "805C000104", "805C000200", "805C000100", "805C000004")) {
            val res = transceiveIso(isoDep, cmd)
            if (isIsoSuccess(res) && res.size >= 6) {
                val bal = parseBigEndian(res, 0, 4)
                if (bal in 0..20_000_000L) return Pair(bal, detectedCardNum)
            }
        }

        // 4. Purse Inquiry (90 32 / 80 32 / 80 30)
        for (cmd in listOf("9032030000", "8032030000", "8032000000", "8030000000")) {
            val res = transceiveIso(isoDep, cmd)
            if ((isIsoSuccess(res) || isDesfireSuccess(res)) && res.size >= 6) {
                val balBe = parseBigEndian(res, 0, 4)
                val balLe = parseLittleEndian(res, 0, 4)
                if (res.size >= 18 && detectedCardNum.isEmpty()) {
                    val num = extractCardNumberFromBytes(res.copyOfRange(8, 16))
                    if (num.isNotEmpty()) detectedCardNum = num
                }
                if (balBe in 0..20_000_000L) return Pair(balBe, detectedCardNum)
                if (balLe in 0..20_000_000L) return Pair(balLe, detectedCardNum)
            }
        }

        // 5. EMV / NSICCS Get Data (9F79 & 9F50)
        for (cmd in listOf("80CA9F7900", "80CA9F7909", "00CA9F7900", "80CA9F5000", "00CA9F5000")) {
            val res = transceiveIso(isoDep, cmd)
            if (isIsoSuccess(res) && res.size >= 8) {
                val body = res.copyOfRange(0, res.size - 2)
                val offset = if (body.size >= 9 && (body[0].toInt() and 0xFF) == 0x9F) 3 else 0
                val bal = parseBcdAmount(body, offset)
                if (bal >= 0) return Pair(bal, detectedCardNum)
            }
        }

        // 6. Pindai Record SFI 1..8
        for (sfi in 1..8) {
            val p2 = "%02X".format((sfi shl 3) or 4)
            for (rec in 1..4) {
                val res = transceiveIso(isoDep, "00B2%02X${p2}00".format(rec))
                if (!isIsoSuccess(res)) break
                if (res.size >= 10) {
                    val body = res.copyOfRange(0, res.size - 2)
                    if (detectedCardNum.isEmpty()) {
                        val num = extractCardNumberFromBytes(body)
                        if (num.isNotEmpty()) detectedCardNum = num
                    }
                    for (idx in 0 until body.size - 8) {
                        val b0 = body[idx].toInt() and 0xFF
                        val b1 = body[idx + 1].toInt() and 0xFF
                        if (b0 == 0x9F && (b1 == 0x79 || b1 == 0x50) && (body[idx + 2].toInt() and 0xFF) == 6) {
                            val bal = parseBcdAmount(body, idx + 3)
                            if (bal >= 0) return Pair(bal, detectedCardNum)
                        }
                    }
                    if (body.size >= 12) {
                        val balBe = parseBigEndian(body, 8, 4)
                        val balLe = parseLittleEndian(body, 8, 4)
                        if (balBe in 1..10_000_000L) return Pair(balBe, detectedCardNum)
                        if (balLe in 1..10_000_000L) return Pair(balLe, detectedCardNum)
                    }
                }
            }
        }

        return Pair(-1L, detectedCardNum)
    }

    private fun tryReadAppletWithGpo(isoDep: IsoDep): Pair<Long, String> {
        val firstPass = tryReadPurseCommands(isoDep)
        if (firstPass.first >= 0) return firstPass

        var cardNum = firstPass.second
        val gpoRes = transceiveIso(isoDep, "80A8000002830000")
        if (isIsoSuccess(gpoRes) && gpoRes.size > 4 && cardNum.isEmpty()) {
            cardNum = extractCardNumberFromBytes(gpoRes.copyOfRange(0, gpoRes.size - 2))
        }

        val secondPass = tryReadPurseCommands(isoDep)
        val finalNum = if (secondPass.second.isNotEmpty()) secondPass.second else cardNum
        return Pair(secondPass.first, finalNum)
    }

    private fun processCardTag(tag: Tag) {
        val uidHex = tag.id.joinToString(":") { "%02X".format(it) }
        val uidCompact = tag.id.joinToString("") { "%02X".format(it) }
        val cleanTechs = tag.techList.map { it.substringAfterLast('.') }.distinct()
        val shortTechLabel = cleanTechs.take(2).joinToString(" • ")

        var issuerKey = "jakcard"
        var cardName = "Kartu Uang Elektronik"
        var bankName = "Smartcard ISO-14443"
        var cardNumber = formatUidAsCardNumber(uidCompact)
        var balance: Long = -1L
        var balanceEncrypted = false
        var lockLabel = "Terenkripsi Bank"
        var statusNote = "Chip NFC terdeteksi"
        var diagInfo = ""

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

        if (isoDep != null) {
            try {
                isoDep.connect()
                isoDep.timeout = 5000

                val histHex = isoDep.historicalBytes?.let { bytesToHex(it) } ?: ""
                val hiLayerHex = isoDep.hiLayerResponse?.let { bytesToHex(it) } ?: ""
                val atrCombined = histHex + hiLayerHex
                diagInfo = atrCombined.take(16)

                val numFromAtr = extractCardNumberFromHex(atrCombined)
                if (numFromAtr.isNotEmpty()) cardNumber = numFromAtr

                if (atrCombined.contains("9902") || atrCombined.contains("00D1") || atrCombined.contains("444B49")) {
                    issuerKey = "jakcard"
                    cardName = "JakCard Bank DKI"
                    bankName = "Bank DKI Jakarta"
                } else if (atrCombined.contains("424341") || atrCombined.contains("466C617A7A", ignoreCase = true) || atrCombined.contains("80318066B084")) {
                    issuerKey = "flazz"
                    cardName = "BCA Flazz"
                    bankName = "Bank Central Asia"
                }

                // LANGKAH 1: Direct Probe SEBELUM mengirim SELECT apa pun
                if (balance < 0) {
                    val direct = tryReadPurseCommands(isoDep)
                    if (direct.second.isNotEmpty()) cardNumber = direct.second
                    if (direct.first >= 0) {
                        balance = direct.first
                        statusNote = "$cardName Terverifikasi"
                    }
                }

                // LANGKAH 2: Dynamic DESFire App & File Discovery (90 6A)
                if (balance < 0) {
                    val desfireRes = tryDynamicDesfireRead(isoDep)
                    if (desfireRes.second.isNotEmpty()) cardNumber = desfireRes.second
                    if (desfireRes.first >= 0) {
                        balance = desfireRes.first
                        statusNote = "$cardName Terverifikasi"
                    }
                }

                // LANGKAH 3: MANDIRI e-MONEY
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

                // LANGKAH 4: BNI TAPCASH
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
                                    val num = extractCardNumberFromBytes(balRes.copyOfRange(8, 16))
                                    if (num.isNotEmpty()) cardNumber = num
                                }
                            }
                            break
                        }
                    }
                }

                // LANGKAH 5: BRI BRIZZI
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
                                val num = extractCardNumberFromBytes(infoRes.copyOfRange(3, 11))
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

                // LANGKAH 6: Enumerasi Applet (Partial RID P2=00/02 + EF.DIR + PPSE + Known AIDs)
                if (balance < 0) {
                    val discoveredAids = discoverAllAppletAids(isoDep)
                    val knownAids = listOf(
                        "A000444B49100001", "A000444B49000001", "A000444B49010001",
                        "A000444B490001", "A000444B491001", "A000444B49200001",
                        "D3600000010000", "D3600000020000", "D3600000030000",
                        "D3600000100000", "D3600000110000", "D3600000D10001",
                        "A0000006140401", "A0000006140402", "A0000006140403",
                        "A0000006140101", "A0000006140201", "A0000006140301",
                        "A00000000386980701", "A00000000386980702", "A00000000386980703",
                        "4A414B43415244", "444B494A414B", "F0444B4901", "F04A414B01",
                        "A0000000180F0000018001", "A000000018434001000001",
                        "A000425249100001"
                    )

                    val allAids = (discoveredAids + knownAids).distinct()
                    val matchedAids = mutableListOf<String>()

                    for (aid in allAids) {
                        val lc = "%02X".format(aid.length / 2)
                        var selRes = transceiveIso(isoDep, "00A40400$lc$aid")
                        if (!isIsoSuccess(selRes)) {
                            selRes = transceiveIso(isoDep, "00A4040C$lc$aid")
                        }
                        if (isIsoSuccess(selRes)) {
                            matchedAids.add(aid)
                            if (aid.startsWith("A000000018")) {
                                issuerKey = "flazz"
                                cardName = "BCA Flazz"
                                bankName = "Bank Central Asia"
                            } else if (aid.startsWith("A000425249")) {
                                issuerKey = "brizzi"
                                cardName = "BRI Brizzi"
                                bankName = "Bank Rakyat Indonesia"
                            }

                            val appletRead = tryReadAppletWithGpo(isoDep)
                            if (appletRead.second.isNotEmpty()) cardNumber = appletRead.second
                            if (appletRead.first >= 0) {
                                balance = appletRead.first
                                statusNote = "$cardName Terverifikasi"
                                break
                            }
                        }
                    }

                    if (matchedAids.isNotEmpty()) {
                        diagInfo = "AID:${matchedAids.joinToString(",")}"
                    }
                }

                // LANGKAH 7: File-ID Tree (3F00 -> DF)
                if (balance < 0) {
                    val mfCmds = listOf("00A40000023F00", "00A4000C023F00")
                    for (mfCmd in mfCmds) {
                        if (isIsoSuccess(transceiveIso(isoDep, mfCmd))) {
                            val rootRead = tryReadAppletWithGpo(isoDep)
                            if (rootRead.second.isNotEmpty()) cardNumber = rootRead.second
                            if (rootRead.first >= 0) {
                                balance = rootRead.first
                                statusNote = "$cardName Terverifikasi"
                                break
                            }
                            for (df in listOf("1001", "1002", "3F01", "DF01", "2001", "2002", "1000", "0001", "0002", "D101", "00D1")) {
                                transceiveIso(isoDep, mfCmd)
                                if (isIsoSuccess(transceiveIso(isoDep, "00A4000002$df")) ||
                                    isIsoSuccess(transceiveIso(isoDep, "00A4000C02$df"))
                                ) {
                                    val dfRead = tryReadAppletWithGpo(isoDep)
                                    if (dfRead.second.isNotEmpty()) cardNumber = dfRead.second
                                    if (dfRead.first >= 0) {
                                        balance = dfRead.first
                                        statusNote = "$cardName Terverifikasi"
                                        break
                                    }
                                }
                            }
                        }
                        if (balance >= 0) break
                    }
                }

                isoDep.close()
            } catch (_: Exception) {
                try { isoDep.close() } catch (_: Exception) {}
                statusNote = "Koneksi terputus — tahan kartu 1 detik di sensor NFC"
            }

            if (balance < 0) {
                balanceEncrypted = true
                lockLabel = if (issuerKey == "flazz") "Terenkripsi SAM BCA" else "Terenkripsi SAM DKI"
                val tagInfo = if (diagInfo.isNotEmpty()) " • $diagInfo" else ""
                statusNote = "$cardName dikunci SAM fisik penerbit$tagInfo"
            }
        } else if (nfcF != null) {
            issuerKey = "kmt"
            cardName = "KMT KAI Commuter"
            bankName = "PT Kereta Commuter Indonesia"
            cardNumber = formatUidAsCardNumber(uidCompact)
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
            statusNote = "JakCard Bank DKI dikunci SAM fisik penerbit."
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
            byteArrayOf(0x42, 0x41, 0x4E, 0x4B, 0x44, 0x4B),
            byteArrayOf(0x31, 0x32, 0x33, 0x34, 0x35, 0x36),
            byteArrayOf(0x11, 0x22, 0x33, 0x44, 0x55, 0x66)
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
                                val num = extractCardNumberFromBytes(data)
                                if (num.isNotEmpty()) foundCardNum = num
                            }
                            if (foundBalance < 0 && isValidMifareValueBlock(data)) {
                                val value = parseLittleEndian(data, 0, 4)
                                if (value in 0..20_000_000L) {
                                    foundBalance = value
                                }
                            }
                            if (foundBalance < 0 && sector >= 1) {
                                val v1 = parseLittleEndian(data, 0, 4)
                                val v2 = parseLittleEndian(data, 8, 4)
                                if (v1 == v2 && v1 in 1..10_000_000L) {
                                    foundBalance = v1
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

    private fun formatUidAsCardNumber(uidHex: String): String {
        val padded = uidHex.padEnd(16, '0').take(16)
        return padded.chunked(4).joinToString(" ")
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

    private fun isDesfireMoreFrames(response: ByteArray): Boolean {
        if (response.size < 2) return false
        val sw1 = response[response.size - 2].toInt() and 0xFF
        val sw2 = response[response.size - 1].toInt() and 0xFF
        return sw1 == 0x91 && sw2 == 0xAF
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
