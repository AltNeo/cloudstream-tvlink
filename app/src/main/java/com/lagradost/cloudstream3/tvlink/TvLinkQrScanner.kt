package com.lagradost.cloudstream3.tvlink

import android.content.Context
import com.google.mlkit.common.MlKitException
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning

internal sealed interface TvLinkScanResult {
    /** Raw QR text. Pass straight to the shared parser; never log it. */
    class Value(val text: String) : TvLinkScanResult
    data object Cancelled : TvLinkScanResult
    data object Downloading : TvLinkScanResult
    data object Unavailable : TvLinkScanResult
}

internal fun interface TvLinkQrScanner {
    fun scan(context: Context, onResult: (TvLinkScanResult) -> Unit)
}

/** Google's code scanner: runs in Play services, needs no camera permission. */
internal object GmsTvLinkQrScanner : TvLinkQrScanner {
    override fun scan(context: Context, onResult: (TvLinkScanResult) -> Unit) {
        try {
            val options = GmsBarcodeScannerOptions.Builder()
                .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
                .build()
            GmsBarcodeScanning.getClient(context, options).startScan()
                .addOnSuccessListener { barcode ->
                    val text = barcode.rawValue
                    onResult(if (text.isNullOrBlank()) TvLinkScanResult.Cancelled else TvLinkScanResult.Value(text))
                }
                .addOnCanceledListener { onResult(TvLinkScanResult.Cancelled) }
                .addOnFailureListener { onResult(classifyScanFailure(it)) }
        } catch (_: Throwable) {
            onResult(TvLinkScanResult.Unavailable)
        }
    }
}

/** Uses the documented [MlKitException] codes; the message text is never inspected. */
internal fun classifyScanFailure(error: Throwable): TvLinkScanResult =
    classifyScanErrorCode((error as? MlKitException)?.errorCode)

internal fun classifyScanErrorCode(code: Int?): TvLinkScanResult = when (code) {
    MlKitException.CANCELLED, MlKitException.CODE_SCANNER_CANCELLED -> TvLinkScanResult.Cancelled
    // Verified against scanner 16.1.0: with the module missing it requests the download, then
    // throws CODE_SCANNER_UNAVAILABLE. Generic UNAVAILABLE and NETWORK_ISSUE are not shown to mean that.
    MlKitException.CODE_SCANNER_UNAVAILABLE -> TvLinkScanResult.Downloading
    else -> TvLinkScanResult.Unavailable
}
