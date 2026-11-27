package com.kue.nfcreader

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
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
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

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
        setContentView(webView)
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

    private fun processCardTag(tag: Tag) {
        val uidHex = tag.id.joinToString(":") { "%02X".format(it) }
        val uidCompact = tag.id.joinToString("") { "%02X".format(it) }
        val techList = tag.techList.map { it.substringAfterLast('.') }

        var issuerKey = "jakcard"
        var cardName = "Kartu Uang Elektronik"
        var bankName = "Smartcard ISO-14443"
        var cardNumber = formatUidAsCardNumber(uidCompact)
        var balance: Long = -1L
        var balanceEncrypted = false
        var statusNote = "Chip NFC terdeteksi"

        val isoDep = IsoDep.get(tag)
        val nfcF = NfcF.get(tag)
        val mifareClassic = MifareClassic.get(tag)

        if (isoDep != null) {
            try {
                isoDep.connect()
                isoDep.timeout = 3000

                val histHex = isoDep.historicalBytes?.let { bytesToHex(it) } ?: ""

                // 1. Cek Mandiri e-Money (AID: 0000000000000001)
                val resEmoney = isoDep.transceive(hexToBytes("00A40400080000000000000001"))
                if (isIsoSuccess(resEmoney)) {
                    issuerKey = "emoney"
                    cardName = "Mandiri e-Money"
                    bankName = "Bank Mandiri"
                    statusNote = "Mandiri e-Money Terverifikasi"

                    val balRes = isoDep.transceive(hexToBytes("00B300003F"))
                    if (isIsoSuccess(balRes) && balRes.size >= 4) {
                        balance = parseLittleEndian(balRes, 0, 4)
                    }

                    val infoRes = isoDep.transceive(hexToBytes("00B2010C3F"))
                    if (isIsoSuccess(infoRes) && infoRes.size >= 8) {
                        val rawNum = bytesToHex(infoRes.copyOfRange(0, 8))
                        if (rawNum.all { it.isDigit() }) {
                            cardNumber = rawNum.chunked(4).joinToString(" ")
                        }
                    }
                } else {
                    // 2. Cek BNI TapCash (AID: A0000006140447415944)
                    val resTapCash = isoDep.transceive(hexToBytes("00A404000AA0000006140447415944"))
                    if (isIsoSuccess(resTapCash)) {
                        issuerKey = "tapcash"
                        cardName = "BNI TapCash"
                        bankName = "Bank Negara Indonesia"
                        statusNote = "BNI TapCash Terverifikasi"

                        val balRes = isoDep.transceive(hexToBytes("9032030000"))
                        if (isIsoSuccess(balRes) && balRes.size >= 4) {
                            balance = parseBigEndian(balRes, 0, 4)
                            if (balRes.size >= 16) {
                                val rawNum = bytesToHex(balRes.copyOfRange(8, 16))
                                if (rawNum.all { it.isDigit() }) {
                                    cardNumber = rawNum.chunked(4).joinToString(" ")
                                }
                            }
                        }
                    } else {
                        // 3. Cek BRI Brizzi (DESFire App 010000 atau ISO AID)
                        val resBrizziDesfire = isoDep.transceive(hexToBytes("905A00000301000000"))
                        val resBrizziIso = if (!isDesfireSuccess(resBrizziDesfire)) {
                            isoDep.transceive(hexToBytes("00A404000AA0000006061234567890"))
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
                                if (isDesfireSuccess(infoRes) && infoRes.size >= 11) {
                                    val rawNum = bytesToHex(infoRes.copyOfRange(3, 11))
                                    if (rawNum.all { it.isDigit() }) {
                                        cardNumber = rawNum.chunked(4).joinToString(" ")
                                    }
                                }
                                val valRes = isoDep.transceive(hexToBytes("906C0000010100"))
                                if (isDesfireSuccess(valRes) && valRes.size >= 4) {
                                    balance = parseLittleEndian(valRes, 0, 4)
                                }
                            }
                        } else {
                            // 4. Cek BCA Flazz (AID Flazz Gen 2 / Historical Bytes)
                            val resFlazz1 = isoDep.transceive(hexToBytes("00A404000BA0000000180F0000018001"))
                            val resFlazz2 = if (!isIsoSuccess(resFlazz1)) {
                                isoDep.transceive(hexToBytes("00A4040007A0000006140401"))
                            } else {
                                byteArrayOf()
                            }

                            if (isIsoSuccess(resFlazz1) || isIsoSuccess(resFlazz2) || histHex.contains("424341")) {
                                issuerKey = "flazz"
                                cardName = "BCA Flazz"
                                bankName = "Bank Central Asia"
                                balanceEncrypted = true
                                statusNote = "BCA Flazz Gen 2 (Saldo terenkripsi SAM BCA)"
                            } else {
                                // 5. Cek JakCard Bank DKI (DESFire App 100000 / ISO AID)
                                val resJakDesfire = isoDep.transceive(hexToBytes("905A00000310000000"))
                                val resJakIso = if (!isDesfireSuccess(resJakDesfire)) {
                                    isoDep.transceive(hexToBytes("00A4040007A0000006140402"))
                                } else {
                                    byteArrayOf()
                                }

                                if (isDesfireSuccess(resJakDesfire) || isIsoSuccess(resJakIso)) {
                                    issuerKey = "jakcard"
                                    cardName = "JakCard Bank DKI"
                                    bankName = "Bank DKI Jakarta"
                                    statusNote = "JakCard Terverifikasi"

                                    if (isDesfireSuccess(resJakDesfire)) {
                                        val valRes = isoDep.transceive(hexToBytes("906C0000010100"))
                                        if (isDesfireSuccess(valRes) && valRes.size >= 4) {
                                            balance = parseLittleEndian(valRes, 0, 4)
                                        }
                                    }
                                } else {
                                    issuerKey = "jakcard"
                                    cardName = "JakCard / Smartcard"
                                    bankName = "ISO-14443-4 Chip"
                                    statusNote = "Chip Smartcard terdeteksi"
                                }
                            }
                        }
                    }
                }
                isoDep.close()
            } catch (e: Exception) {
                statusNote = "Koneksi chip terputus — tahan kartu 1 detik"
            }
        } else if (nfcF != null) {
            // 6. KMT KAI Commuter (Sony FeliCa)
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
        } else if (mifareClassic != null) {
            issuerKey = "jakcard"
            cardName = "JakCard / MIFARE"
            bankName = "MIFARE Classic 1K/4K"
            statusNote = "Kartu MIFARE terdeteksi"
        }

        val payload = JSONObject().apply {
            put("uid", uidHex)
            put("issuerKey", issuerKey)
            put("cardName", cardName)
            put("bankName", bankName)
            put("cardNumber", cardNumber)
            put("balance", balance)
            put("balanceEncrypted", balanceEncrypted)
            put("techList", techList.joinToString(", "))
            put("statusNote", statusNote)
        }

        runOnUiThread {
            webView.evaluateJavascript(
                "window.onNativeCardScanned && window.onNativeCardScanned($payload);",
                null
            )
        }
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
    }
}
