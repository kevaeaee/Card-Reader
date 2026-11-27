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
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    private lateinit var rootContainer: FrameLayout
    private lateinit var webView: WebView
    private var nfcAdapter: NfcAdapter? = null
    private var pendingIntent: PendingIntent? = null

    @Volatile
    private var balanceReaderEnabled: Boolean = true

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.cacheMode = WebSettings.LOAD_DEFAULT
            settings.mediaPlaybackRequiresUserGesture = false
            webViewClient = WebViewClient()
            webChromeClient = WebChromeClient()
            addJavascriptInterface(NativeNfcBridge(), "AndroidNFC")
        }

        // Bungkus WebView dalam FrameLayout agar aman dari status bar & kamera depan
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

        ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { view, windowInsets ->
            val insets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(insets.left, insets.top, insets.right, insets.bottom)
            windowInsets
        }

        WindowInsetsControllerCompat(window, window.decorView).isAppearanceLightStatusBars = false

        setContentView(rootContainer)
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

    private fun updateForegroundDispatch() {
        val adapter = nfcAdapter ?: return
        try {
            if (balanceReaderEnabled && adapter.isEnabled) {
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
            if (!balanceReaderEnabled) {
                runOnUiThread {
                    webView.evaluateJavascript(
                        "window.onReaderPausedTap && window.onReaderPausedTap();",
                        null
                    )
                }
                return
            }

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
        return res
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
        var lockLabel = "Terenkripsi SAM"
        var statusNote = "Chip NFC terdeteksi"

        val isoDep = IsoDep.get(tag)
        val nfcF = NfcF.get(tag)

        if (isoDep != null) {
            try {
                isoDep.connect()
                isoDep.timeout = 3500

                val histHex = isoDep.historicalBytes?.let { bytesToHex(it) } ?: ""
                val hiLayerHex = isoDep.hiLayerResponse?.let { bytesToHex(it) } ?: ""
                val atrCombined = histHex + hiLayerHex

                // 1. MANDIRI e-MONEY (AID: 0000000000000001)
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

                    var balRes = transceiveIso(isoDep, "00B300003F")
                    if (!isIsoSuccess(balRes)) {
                        balRes = transceiveIso(isoDep, "00B3000004")
                    }
                    if (isIsoSuccess(balRes) && balRes.size >= 6) {
                        balance = parseLittleEndian(balRes, 0, 4)
                    }
                } else {
                    // 2. BNI TAPCASH
                    var resTapCash = transceiveIso(isoDep, "00A4040008A000424E49100001")
                    if (!isIsoSuccess(resTapCash)) {
                        resTapCash = transceiveIso(isoDep, "00A4040008A000424E49999999")
                    }
                    if (isIsoSuccess(resTapCash)) {
                        issuerKey = "tapcash"
                        cardName = "BNI TapCash"
                        bankName = "Bank Negara Indonesia"
                        statusNote = "BNI TapCash Terverifikasi"

                        val balRes = transceiveIso(isoDep, "9032030000")
                        if ((isIsoSuccess(balRes) || isDesfireSuccess(balRes)) && balRes.size >= 6) {
                            balance = parseBigEndian(balRes, 0, 4)
                            if (balRes.size >= 18) {
                                val rawNum = bytesToHex(balRes.copyOfRange(8, 16))
                                if (rawNum.all { it.isDigit() }) {
                                    cardNumber = rawNum.chunked(4).joinToString(" ")
                                }
                            }
                        }
                    } else {
                        // 3. BRI BRIZZI
                        val resBrizziDesfire = isoDep.transceive(hexToBytes("905A00000301000000"))
                        val resBrizziIso = if (!isDesfireSuccess(resBrizziDesfire)) {
                            transceiveIso(isoDep, "00A4040008A000425249100001")
                        } else {
                            byteArrayOf()
                        }

                        if (isDesfireSuccess(resBrizziDesfire) || isIsoSuccess(resBrizziIso)) {
                            issuerKey = "brizzi"
                            cardName = "BRI Brizzi"
                            bankName = "Bank Rakyat Indonesia"
                            statusNote = "BRI Brizzi Terverifikasi"

                            if (isDesfireSuccess(resBrizziDesfire)) {
                                val infoRes = isoDep.transceive(hexToBytes("90BD0000070000000017000000"))
                                if (isDesfireSuccess(infoRes) && infoRes.size >= 13) {
                                    val rawNum = bytesToHex(infoRes.copyOfRange(3, 11))
                                    if (rawNum.all { it.isDigit() }) {
                                        cardNumber = rawNum.chunked(4).joinToString(" ")
                                    }
                                }
                                val valRes = isoDep.transceive(hexToBytes("906C0000010100"))
                                if (isDesfireSuccess(valRes) && valRes.size >= 6) {
                                    balance = parseLittleEndian(valRes, 0, 4)
                                }
                            }
                        } else {
                            // 4. BCA FLAZZ (Gen 1 & Gen 2)
                            var resFlazz = transceiveIso(isoDep, "00A404000BA0000000180F0000018001")
                            if (!isIsoSuccess(resFlazz)) {
                                resFlazz = transceiveIso(isoDep, "00A404000BA000000018434001000001")
                            }
                            if (!isIsoSuccess(resFlazz)) {
                                resFlazz = transceiveIso(isoDep, "00A4040007A0000006140401")
                            }

                            val isFlazzAtr = atrCombined.contains("424341") ||
                                    atrCombined.contains("466C617A7A", ignoreCase = true) ||
                                    atrCombined.contains("80318066B084")

                            if (isIsoSuccess(resFlazz) || isFlazzAtr) {
                                issuerKey = "flazz"
                                cardName = "BCA Flazz"
                                bankName = "Bank Central Asia"

                                val rec1 = transceiveIso(isoDep, "00B2010400")
                                val rec2 = transceiveIso(isoDep, "00B0000010")
                                if (isIsoSuccess(rec1) && rec1.size >= 14) {
                                    val rawNum = bytesToHex(rec1.copyOfRange(0, 8))
                                    if (rawNum.all { it.isDigit() }) {
                                        cardNumber = rawNum.chunked(4).joinToString(" ")
                                    }
                                    balance = parseBigEndian(rec1, 8, 4)
                                    statusNote = "BCA Flazz Gen 1 Terverifikasi"
                                } else if (isIsoSuccess(rec2) && rec2.size >= 14) {
                                    balance = parseBigEndian(rec2, 8, 4)
                                    statusNote = "BCA Flazz Terverifikasi"
                                } else {
                                    balanceEncrypted = true
                                    lockLabel = "Terenkripsi SAM BCA"
                                    statusNote = "Kartu BCA Flazz terdeteksi otomatis. Saldo dikunci enkripsi SAM BCA."
                                }
                            } else {
                                // 5. JAKCARD BANK DKI (ATR 00D1 / AID DKI)
                                var resJakDesfire = isoDep.transceive(hexToBytes("905A00000310000000"))
                                if (!isDesfireSuccess(resJakDesfire)) {
                                    resJakDesfire = isoDep.transceive(hexToBytes("905A00000320000000"))
                                }
                                var resJakIso = if (!isDesfireSuccess(resJakDesfire)) {
                                    transceiveIso(isoDep, "00A4040008A000444B49100001")
                                } else {
                                    byteArrayOf()
                                }
                                if (!isDesfireSuccess(resJakDesfire) && !isIsoSuccess(resJakIso)) {
                                    resJakIso = transceiveIso(isoDep, "00A4040007A0000006140402")
                                }

                                val isDkiAtr = atrCombined.contains("00D1") || atrCombined.contains("444B49")

                                if (isDesfireSuccess(resJakDesfire) || isIsoSuccess(resJakIso) || isDkiAtr) {
                                    issuerKey = "jakcard"
                                    cardName = "JakCard Bank DKI"
                                    bankName = "Bank DKI Jakarta"

                                    if (isDesfireSuccess(resJakDesfire)) {
                                        val valRes = isoDep.transceive(hexToBytes("906C0000010100"))
                                        if (isDesfireSuccess(valRes) && valRes.size >= 6) {
                                            balance = parseLittleEndian(valRes, 0, 4)
                                            statusNote = "JakCard Bank DKI Terverifikasi"
                                        }
                                    }

                                    if (balance < 0) {
                                        balanceEncrypted = true
                                        lockLabel = "Terenkripsi Bank DKI"
                                        statusNote = "JakCard Bank DKI terdeteksi. Saldo dikunci enkripsi MIFARE/SAM Bank DKI."
                                    }
                                } else {
                                    issuerKey = "jakcard"
                                    cardName = "Kartu Smartcard"
                                    bankName = "ISO-14443-4 Chip"
                                    balanceEncrypted = true
                                    lockLabel = "Chip Terkunci"
                                    statusNote = "Chip terdeteksi, namun data saldo dilindungi kunci internal penerbit."
                                }
                            }
                        }
                    }
                }
                isoDep.close()
            } catch (e: Exception) {
                statusNote = "Koneksi terputus — tahan kartu 1 detik di sensor NFC"
            }

            if (balance < 0 && MifareClassic.get(tag) != null) {
                val mfcBal = tryReadMifareValueBlock(tag)
                if (mfcBal >= 0) {
                    balance = mfcBal
                    balanceEncrypted = false
                    cardName = "JakCard Bank DKI"
                    bankName = "Bank DKI Jakarta"
                    statusNote = "Saldo JakCard terbaca dari sektor kartu"
                }
            }
        } else if (nfcF != null) {
            // 6. KMT KAI COMMUTER (Sony FeliCa)
            issuerKey = "kmt"
            cardName = "KMT KAI Commuter"
            bankName = "PT Kereta Commuter Indonesia"
            cardNumber = formatUidAsCardNumber(uidCompact)
            statusNote = "Kartu Multi Trip (FeliCa) terdeteksi"

            try {
                nfcF.connect()
                nfcF.timeout = 2500
                val idm = tag.id
                if (idm.size == 8) {
                    val readCmd = ByteArray(16)
                    readCmd[0] = 16
                    readCmd[1] = 0x06
                    System.arraycopy(idm, 0, readCmd, 2, 8)
                    readCmd[10] = 0x01
                    readCmd[11] = 0x0F
                    readCmd[12] = 0x09
                    readCmd[13] = 0x01
                    readCmd[14] = 0x80.toByte()
                    readCmd[15] = 0x00

                    val felicaRes = nfcF.transceive(readCmd)
                    if (felicaRes.size >= 17 && felicaRes[10] == 0x00.toByte() && felicaRes[11] == 0x00.toByte()) {
                        balance = parseLittleEndian(felicaRes, 13, 4)
                        statusNote = "KMT KAI Commuter Terverifikasi"
                    }
                }
                nfcF.close()
            } catch (_: Exception) {
            }
        } else if (MifareClassic.get(tag) != null) {
            issuerKey = "jakcard"
            cardName = "JakCard Bank DKI"
            bankName = "Bank DKI Jakarta"
            val mfcBal = tryReadMifareValueBlock(tag)
            if (mfcBal >= 0) {
                balance = mfcBal
                statusNote = "JakCard Terverifikasi"
            } else {
                balanceEncrypted = true
                lockLabel = "Terenkripsi Bank DKI"
                statusNote = "JakCard Bank DKI terdeteksi. Sektor saldo dikunci kunci bank."
            }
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

    private fun tryReadMifareValueBlock(tag: Tag): Long {
        val mfc = MifareClassic.get(tag) ?: return -1L
        val keys = listOf(
            MifareClassic.KEY_DEFAULT,
            MifareClassic.KEY_NFC_FORUM,
            MifareClassic.KEY_MIFARE_APPLICATION_DIRECTORY
        )
        try {
            mfc.connect()
            val maxSector = minOf(mfc.sectorCount, 8)
            for (sector in 1 until maxSector) {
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
                        val data = mfc.readBlock(firstBlock + b)
                        if (data.size == 16 && isValidMifareValueBlock(data)) {
                            val value = parseLittleEndian(data, 0, 4)
                            if (value in 0..20_000_000L) {
                                mfc.close()
                                return value
                            }
                        }
                    }
                }
            }
            mfc.close()
        } catch (_: Exception) {
            try { mfc.close() } catch (_: Exception) {}
        }
        return -1L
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
        fun setBalanceReaderEnabled(enabled: Boolean) {
            balanceReaderEnabled = enabled
            runOnUiThread {
                updateForegroundDispatch()
            }
        }

        @JavascriptInterface
        fun isBalanceReaderEnabled(): Boolean = balanceReaderEnabled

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
