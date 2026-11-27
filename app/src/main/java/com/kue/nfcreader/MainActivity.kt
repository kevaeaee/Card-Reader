package com.kue.nfcreader

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.tech.IsoDep
import android.nfc.tech.NfcA
import android.nfc.tech.NfcF
import android.os.Build
import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private var nfcAdapter: NfcAdapter? = null
    private var pendingIntent: PendingIntent? = null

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
        setContentView(webView)
        webView.loadUrl("file:///android_asset/index.html")

        nfcAdapter = NfcAdapter.getDefaultAdapter(this)
        val intent = Intent(this, javaClass).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_MUTABLE
        } else {
            0
        }
        pendingIntent = PendingIntent.getActivity(this, 0, intent, flags)

        // Tangani jika aplikasi dibuka langsung karena tap kartu
        intent?.let { handleNfcIntent(it) }
    }

    override fun onResume() {
        super.onResume()
        // Mengunci NFC agar tidak mental ke aplikasi lain saat aplikasi ini terbuka
        nfcAdapter?.enableForegroundDispatch(this, pendingIntent, null, null)
    }

    override fun onPause() {
        super.onPause()
        nfcAdapter?.disableForegroundDispatch(this)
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

    private fun processCardTag(tag: Tag) {
        val uidHex = tag.id.joinToString(":") { "%02X".format(it) }
        val techList = tag.techList.map { it.substringAfterLast('.') }

        var issuerKey = "emoney"
        var cardName = "Kartu Uang Elektronik (IsoDep)"
        var cardNumber = "6032 •••• •••• " + uidHex.takeLast(5).replace(":", "")
        var balance: Long = -1L
        var statusNote = "Chip terdeteksi"

        val isoDep = IsoDep.get(tag)
        val nfcF = NfcF.get(tag)

        if (isoDep != null) {
            try {
                isoDep.connect()
                isoDep.timeout = 3000

                // 1. Cek Mandiri e-Money (AID: 00 00 00 00 00 00 01)
                val selectEmoney = hexToBytes("00A40400080000000000000001")
                val resEmoney = isoDep.transceive(selectEmoney)
                if (isSuccess(resEmoney)) {
                    issuerKey = "emoney"
                    cardName = "Mandiri e-Money"
                    // Perintah baca saldo e-Money
                    val balCmd = hexToBytes("00B300003F")
                    val balRes = isoDep.transceive(balCmd)
                    if (isSuccess(balRes) && balRes.size >= 4) {
                        balance = parseLittleEndianBalance(balRes, 0, 4)
                    }
                    // Baca nomor kartu 16 digit (8 byte BCD)
                    val infoCmd = hexToBytes("00B2010C3F")
                    val infoRes = isoDep.transceive(infoCmd)
                    if (isSuccess(infoRes) && infoRes.size >= 8) {
                        val rawNum = bytesToHex(infoRes.copyOfRange(0, 8))
                        if (rawNum.all { it.isDigit() }) {
                            cardNumber = rawNum.chunked(4).joinToString(" ")
                        }
                    }
                    statusNote = "Mandiri e-Money Terverifikasi"
                } else {
                    // 2. Cek BNI TapCash (AID: A0 00 00 06 14 04 47 41 59 44)
                    val selectTapCash = hexToBytes("00A404000AA0000006140447415944")
                    val resTapCash = isoDep.transceive(selectTapCash)
                    if (isSuccess(resTapCash)) {
                        issuerKey = "tapcash"
                        cardName = "BNI TapCash"
                        val balCmd = hexToBytes("9032030000")
                        val balRes = isoDep.transceive(balCmd)
                        if (isSuccess(balRes) && balRes.size >= 4) {
                            balance = parseBigEndianBalance(balRes, 0, 4)
                        }
                        statusNote = "BNI TapCash Terverifikasi"
                    } else {
                        // 3. Cek BRI Brizzi (AID: A0 00 00 06 06 12 34 56 78 90)
                        val selectBrizzi = hexToBytes("00A404000AA0000006061234567890")
                        val resBrizzi = isoDep.transceive(selectBrizzi)
                        if (isSuccess(resBrizzi)) {
                            issuerKey = "brizzi"
                            cardName = "BRI Brizzi"
                            statusNote = "BRI Brizzi Terdeteksi (SAM diperlukan untuk dekripsi)"
                        } else {
                            // 4. Cek BCA Flazz / JakCard
                            val selectFlazz = hexToBytes("00A404000BA0000000180F0000018001")
                            val resFlazz = isoDep.transceive(selectFlazz)
                            if (isSuccess(resFlazz)) {
                                issuerKey = "flazz"
                                cardName = "BCA Flazz"
                                statusNote = "BCA Flazz Gen 2 Terdeteksi"
                            } else {
                                issuerKey = "jakcard"
                                cardName = "Kartu ISO-DEP / JakCard"
                                statusNote = "Chip Smartcard ISO-14443-4 terbaca"
                            }
                        }
                    }
                }
                isoDep.close()
            } catch (e: Exception) {
                statusNote = "Kartu bergeser terlalu cepat: ${e.message}"
            }
        } else if (nfcF != null) {
            // KMT KAI Commuter menggunakan FeliCa (NfcF)
            issuerKey = "kmt"
            cardName = "KMT KAI Commuter (FeliCa)"
            statusNote = "Kartu Multi Trip FeliCa terdeteksi"
        }

        val payload = JSONObject().apply {
            put("uid", uidHex)
            put("issuerKey", issuerKey)
            put("cardName", cardName)
            put("cardNumber", cardNumber)
            put("balance", balance)
            put("techList", techList.joinToString(", "))
            put("statusNote", statusNote)
        }

        runOnUiThread {
            webView.evaluateJavascript(
                "window.onNativeCardScanned && window.onNativeCardScanned(${payload});",
                null
            )
        }
    }

    private fun isSuccess(response: ByteArray): Boolean {
        if (response.size < 2) return false
        val sw1 = response[response.size - 2].toInt() and 0xFF
        val sw2 = response[response.size - 1].toInt() and 0xFF
        return sw1 == 0x90 && sw2 == 0x00
    }

    private fun parseLittleEndianBalance(data: ByteArray, offset: Int, len: Int): Long {
        var result = 0L
        for (i in 0 until len) {
            result = result or ((data[offset + i].toLong() and 0xFF) shl (8 * i))
        }
        return result
    }

    private fun parseBigEndianBalance(data: ByteArray, offset: Int, len: Int): Long {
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
    }
}
