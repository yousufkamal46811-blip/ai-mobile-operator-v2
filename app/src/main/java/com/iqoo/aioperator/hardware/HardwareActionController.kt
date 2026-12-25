package com.iqoo.aioperator.hardware

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.AudioManager
import android.media.ImageReader
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.provider.AlarmClock
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import com.iqoo.aioperator.ai.GeminiRestClient
import com.iqoo.aioperator.data.OperatorPreferences
import com.iqoo.aioperator.service.OperatorAccessibilityService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.coroutines.resume

sealed interface HardwareCommandResult {
    data object NotHandled : HardwareCommandResult
    data class Handled(val spokenBangla: String) : HardwareCommandResult
}

/**
 * Direct Camera2 headless photo capture + Gemini Live Vision/OCR + zero-quota hardware controls.
 */
class HardwareActionController(
    context: Context,
    private val preferences: OperatorPreferences,
    private val restClient: GeminiRestClient
) {
    private val appContext = context.applicationContext
    private val cameraManager = appContext.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    @Volatile
    private var torchEnabled = false

    suspend fun tryHandleVoiceCommand(rawCommand: String): HardwareCommandResult {
        val text = rawCommand.trim()
        if (text.isEmpty()) return HardwareCommandResult.NotHandled
        val lower = text.lowercase()

        // 1) Camera capture & live vision ("ছবি তোলো", "সেলফি তোলো", "সামনে কী আছে দেখো", "কাগজটা পড়ে শোনাও")
        val wantsSelfie = lower.contains("সেলফি") || lower.contains("selfie") || lower.contains("সামনের ক্যামেরা")
        val wantsVision = lower.contains("কী আছে দেখো") || lower.contains("কি আছে দেখো") ||
            lower.contains("দেখে বলো") || lower.contains("পড়ে শোনাও") || lower.contains("পড়ে শোনাও") ||
            lower.contains("কাগজটা পড়") || lower.contains("কাগজটা পড়") || lower.contains("what is in front") ||
            lower.contains("read this paper") || lower.contains("scan this")
        val wantsPhoto = wantsSelfie || lower.contains("ছবি তোলো") || lower.contains("ছবি তুল") ||
            lower.contains("ফটো তোলো") || lower.contains("take photo") || lower.contains("take a photo")

        if (wantsVision || wantsPhoto) {
            return if (wantsVision) {
                captureAndAnalyzeVision(useFrontCamera = wantsSelfie, promptHint = text)
            } else {
                val res = captureAndSavePhoto(useFrontCamera = wantsSelfie)
                HardwareCommandResult.Handled(res.spokenBangla)
            }
        }

        // 2) Flashlight / Torch (zero quota, instant)
        if (lower.contains("টর্চ") || lower.contains("ফ্ল্যাশলাইট") || lower.contains("ফ্ল্যাশ") ||
            lower.contains("লাইট জ্বালাও") || lower.contains("লাইট বন্ধ") || lower.contains("torch") ||
            lower.contains("flashlight")
        ) {
            val turnOff = lower.contains("বন্ধ") || lower.contains("নিভাও") || lower.contains("অফ") || lower.contains("off")
            val turnOn = lower.contains("চালু") || lower.contains("জ্বালাও") || lower.contains("অন") || lower.contains("on")
            val target = when {
                turnOff -> false
                turnOn -> true
                else -> !torchEnabled
            }
            return HardwareCommandResult.Handled(setTorch(target))
        }

        // 3) Volume & Sound Profile
        if (lower.contains("সাইলেন্ট") || lower.contains("নীরব") || lower.contains("silent mode")) {
            return HardwareCommandResult.Handled(setRingerMode(AudioManager.RINGER_MODE_SILENT, "ফোনটি সাইলেন্ট মোডে দিয়েছি।"))
        }
        if (lower.contains("ভাইব্রেট") || lower.contains("vibrate mode")) {
            return HardwareCommandResult.Handled(setRingerMode(AudioManager.RINGER_MODE_VIBRATE, "ফোনটি ভাইব্রেট মোডে দিয়েছি।"))
        }
        if (lower.contains("সাউন্ড চালু") || lower.contains("নরমাল মোড") || lower.contains("ring mode")) {
            return HardwareCommandResult.Handled(setRingerMode(AudioManager.RINGER_MODE_NORMAL, "ফোনের রিংগার চালু করেছি।"))
        }
        if (lower.contains("ভলিউম বাড়াও") || lower.contains("ভলিউম বাড়াও") || lower.contains("সাউন্ড বাড়াও") || lower.contains("volume up")) {
            return HardwareCommandResult.Handled(adjustVolume(AudioManager.ADJUST_RAISE, "ভলিউম বাড়িয়ে দিয়েছি।"))
        }
        if (lower.contains("ভলিউম কমাও") || lower.contains("সাউন্ড কমাও") || lower.contains("volume down")) {
            return HardwareCommandResult.Handled(adjustVolume(AudioManager.ADJUST_LOWER, "ভলিউম কমিয়ে দিয়েছি।"))
        }
        if (lower.contains("ফুল ভলিউম") || lower.contains("ভলিউম ফুল") || lower.contains("max volume")) {
            return HardwareCommandResult.Handled(setMaxVolume())
        }

        // 4) Screenshot via Accessibility Global Action (API 28+)
        if (lower.contains("স্ক্রিনশট") || lower.contains("screenshot")) {
            val svc = OperatorAccessibilityService.instance
            val ok = svc?.takeSystemScreenshot() ?: false
            return HardwareCommandResult.Handled(
                if (ok) "জি বস, স্ক্রিনশট নিয়ে নিয়েছি।"
                else if (svc == null) "স্ক্রিনশট নেওয়ার জন্য Accessibility চালু করুন।"
                else "এই ডিভাইসে সরাসরি স্ক্রিনশট সাপোর্ট করছে না।"
            )
        }

        // 5) Alarm & Timer
        if (lower.contains("অ্যালার্ম") || lower.contains("এলার্ম") || lower.contains("alarm")) {
            return HardwareCommandResult.Handled(trySetAlarm(text))
        }
        if (lower.contains("টাইমার") || lower.contains("timer")) {
            return HardwareCommandResult.Handled(trySetTimer(text))
        }

        // 6) Clipboard read / copy
        if (lower.contains("ক্লিপবোর্ড পড়ো") || lower.contains("ক্লিপবোর্ড পড়ো") ||
            lower.contains("কপি কী আছে") || lower.contains("কি কপি আছে") || lower.contains("read clipboard")
        ) {
            return HardwareCommandResult.Handled(readClipboardBangla())
        }
        if (lower.startsWith("কপি করো") || lower.startsWith("কপি কর")) {
            val payload = text.removePrefix("কপি করো").removePrefix("কপি কর").trim(' ', ':', '।', '-')
            if (payload.isNotBlank()) {
                copyToClipboard(payload)
                return HardwareCommandResult.Handled("জি বস, ক্লিপবোর্ডে কপি করে দিয়েছি।")
            }
        }

        // 7) Direct Dial / Call (numeric phone number extracted cleanly)
        val phoneMatch = Regex("""(?:\+?88)?(01[3-9]\d{8}|\d{7,15})""").find(convertBanglaDigits(text))
        if (phoneMatch != null && (lower.contains("কল") || lower.contains("ফোন দাও") || lower.contains("ডায়াল") || lower.contains("call") || lower.contains("dial"))) {
            val number = phoneMatch.groupValues[1]
            return HardwareCommandResult.Handled(dialOrCallNumber(number))
        }

        return HardwareCommandResult.NotHandled
    }

    data class CaptureOutcome(val ok: Boolean, val uri: Uri?, val jpegBytes: ByteArray?, val spokenBangla: String)

    @SuppressLint("MissingPermission")
    suspend fun captureAndSavePhoto(useFrontCamera: Boolean): CaptureOutcome = withContext(Dispatchers.IO) {
        if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            return@withContext CaptureOutcome(
                ok = false,
                uri = null,
                jpegBytes = null,
                spokenBangla = "ক্যামেরা পারমিশন দেওয়া নেই। সেটিংস ট্যাব থেকে ক্যামেরা অনুমতি দিন।"
            )
        }
        val cm = cameraManager ?: return@withContext CaptureOutcome(
            ok = false, uri = null, jpegBytes = null, spokenBangla = "ডিভাইসে ক্যামেরা পাওয়া যায়নি।"
        )

        val lensTarget = if (useFrontCamera) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
        val cameraId = runCatching {
            cm.cameraIdList.firstOrNull { id ->
                cm.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == lensTarget
            } ?: cm.cameraIdList.firstOrNull()
        }.getOrNull() ?: return@withContext CaptureOutcome(
            ok = false, uri = null, jpegBytes = null, spokenBangla = "ক্যামেরা চালু করা যায়নি।"
        )

        val sensorOrientation = runCatching {
            cm.getCameraCharacteristics(cameraId).get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        }.getOrDefault(90)

        val rawBytes = captureSingleJpeg(cm, cameraId)
            ?: return@withContext CaptureOutcome(
                ok = false, uri = null, jpegBytes = null, spokenBangla = "ছবি তুলতে একটু সমস্যা হয়েছে। আবার চেষ্টা করুন।"
            )

        val rotatedBytes = rotateAndResizeJpeg(rawBytes, sensorOrientation, useFrontCamera, maxDim = 1280)
        val savedUri = saveJpegToGallery(rotatedBytes, if (useFrontCamera) "selfie" else "photo")
        val label = if (useFrontCamera) "সেলফি" else "ছবি"
        val msg = if (savedUri != null) {
            "জি বস, $label তুলে গ্যালারিতে সেভ করে দিয়েছি।"
        } else {
            "জি বস, $label তুলেছি, তবে গ্যালারিতে সেভ করতে পারেনি।"
        }
        CaptureOutcome(ok = true, uri = savedUri, jpegBytes = rotatedBytes, spokenBangla = msg)
    }

    suspend fun captureAndAnalyzeVision(useFrontCamera: Boolean, promptHint: String): HardwareCommandResult {
        val capture = captureAndSavePhoto(useFrontCamera = useFrontCamera)
        val bytes = capture.jpegBytes ?: return HardwareCommandResult.Handled(capture.spokenBangla)
        val isDocRead = promptHint.contains("পড়") || promptHint.contains("পড়") || promptHint.contains("কাগজ") || promptHint.contains("read")
        val ocr = restClient.analyzeImageOcr(
            model = preferences.settings.value.plannerModel,
            jpegBytes = bytes,
            targetLang = "Bangla",
            fallbackModel = preferences.settings.value.plannerFallbackModel
        )
        val spoken = when {
            isDocRead && ocr.rawText.isNotBlank() -> ocr.translation.ifBlank { ocr.rawText.take(280) }
            ocr.summary.isNotBlank() -> ocr.summary
            ocr.translation.isNotBlank() -> ocr.translation
            else -> "ছবিটি তুলেছি, তবে লেখা বা দৃশ্য স্পষ্ট বোঝা যায়নি।"
        }
        return HardwareCommandResult.Handled(spoken.take(360))
    }

    @SuppressLint("MissingPermission")
    private suspend fun captureSingleJpeg(cm: CameraManager, cameraId: String): ByteArray? {
        val thread = HandlerThread("AiOperatorCam").apply { start() }
        val handler = Handler(thread.looper)
        return try {
            withTimeoutOrNull(8_000L) {
                suspendCancellableCoroutine<ByteArray?> { cont ->
                    var finished = false
                    var camDevice: CameraDevice? = null
                    var captureSession: CameraCaptureSession? = null
                    val reader = ImageReader.newInstance(1280, 960, ImageFormat.JPEG, 2)

                    fun finish(data: ByteArray?) {
                        if (finished) return
                        finished = true
                        runCatching { captureSession?.close() }
                        runCatching { camDevice?.close() }
                        runCatching { reader.close() }
                        if (cont.isActive) cont.resume(data)
                    }

                    reader.setOnImageAvailableListener({ ir ->
                        val img = runCatching { ir.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
                        val data = runCatching {
                            val buffer = img.planes[0].buffer
                            ByteArray(buffer.remaining()).also { buffer.get(it) }
                        }.getOrNull()
                        runCatching { img.close() }
                        finish(data)
                    }, handler)

                    cont.invokeOnCancellation { finish(null) }

                    runCatching {
                        cm.openCamera(
                            cameraId,
                            object : CameraDevice.StateCallback() {
                                override fun onOpened(camera: CameraDevice) {
                                    camDevice = camera
                                    runCatching {
                                        @Suppress("DEPRECATION")
                                        camera.createCaptureSession(
                                            listOf(reader.surface),
                                            object : CameraCaptureSession.StateCallback() {
                                                override fun onConfigured(session: CameraCaptureSession) {
                                                    captureSession = session
                                                    runCatching {
                                                        val req = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                                                            addTarget(reader.surface)
                                                            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                                                            set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                                                        }
                                                        session.capture(req.build(), null, handler)
                                                    }.onFailure { finish(null) }
                                                }

                                                override fun onConfigureFailed(session: CameraCaptureSession) {
                                                    finish(null)
                                                }
                                            },
                                            handler
                                        )
                                    }.onFailure { finish(null) }
                                }

                                override fun onDisconnected(camera: CameraDevice) {
                                    finish(null)
                                }

                                override fun onError(camera: CameraDevice, error: Int) {
                                    finish(null)
                                }
                            },
                            handler
                        )
                    }.onFailure { finish(null) }
                }
            }
        } finally {
            runCatching { thread.quitSafely() }
        }
    }

    private fun rotateAndResizeJpeg(
        rawBytes: ByteArray,
        sensorOrientation: Int,
        mirrorFront: Boolean,
        maxDim: Int
    ): ByteArray {
        val original = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size) ?: return rawBytes
        val scale = minOf(
            1f,
            maxDim.toFloat() / maxOf(original.width, original.height).coerceAtLeast(1)
        )
        val matrix = Matrix().apply {
            if (scale < 1f) postScale(scale, scale)
            if (sensorOrientation != 0) postRotate(sensorOrientation.toFloat())
            if (mirrorFront) postScale(-1f, 1f)
        }
        val transformed = Bitmap.createBitmap(original, 0, 0, original.width, original.height, matrix, true)
        val out = ByteArrayOutputStream()
        transformed.compress(Bitmap.CompressFormat.JPEG, 82, out)
        if (transformed !== original) original.recycle()
        transformed.recycle()
        return out.toByteArray()
    }

    private fun saveJpegToGallery(jpegBytes: ByteArray, prefix: String): Uri? {
        return runCatching {
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val filename = "AIOperator_${prefix}_$stamp.jpg"
            val resolver = appContext.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, filename)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/AIOperator")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
            }
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
            resolver.openOutputStream(uri)?.use { it.write(jpegBytes) }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            }
            uri
        }.getOrNull()
    }

    fun setTorch(enable: Boolean): String {
        val cm = cameraManager ?: return "ফোনে ফ্ল্যাশলাইট পাওয়া যায়নি।"
        return runCatching {
            val id = cm.cameraIdList.firstOrNull { cid ->
                cm.getCameraCharacteristics(cid).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: return "এই ডিভাইসে টর্চ সাপোর্ট নেই।"
            cm.setTorchMode(id, enable)
            torchEnabled = enable
            if (enable) "জি বস, টর্চ জ্বালিয়ে দিয়েছি।" else "জি বস, টর্চ বন্ধ করে দিয়েছি।"
        }.getOrElse {
            "টর্চ পরিবর্তন করা যায়নি।"
        }
    }

    private fun setRingerMode(mode: Int, successBangla: String): String {
        val am = audioManager ?: return "সাউন্ড সেটিংস পাওয়া যায়নি।"
        return runCatching {
            am.ringerMode = mode
            successBangla
        }.getOrElse {
            "সাইলেন্ট বা রিংগার মোড পরিবর্তনের অনুমতি নেই।"
        }
    }

    private fun adjustVolume(direction: Int, successBangla: String): String {
        val am = audioManager ?: return "ভলিউম নিয়ন্ত্রণ পাওয়া যায়নি।"
        return runCatching {
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, AudioManager.FLAG_SHOW_UI)
            successBangla
        }.getOrElse { "ভলিউম পরিবর্তন করা যায়নি।" }
    }

    private fun setMaxVolume(): String {
        val am = audioManager ?: return "ভলিউম নিয়ন্ত্রণ পাওয়া যায়নি।"
        return runCatching {
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            am.setStreamVolume(AudioManager.STREAM_MUSIC, max, AudioManager.FLAG_SHOW_UI)
            "ভলিউম সর্বোচ্চ করে দিয়েছি।"
        }.getOrElse { "ভলিউম পরিবর্তন করা যায়নি।" }
    }

    private fun trySetAlarm(rawText: String): String {
        val normalized = convertBanglaDigits(rawText.lowercase())
        val timeRegex = Regex("""(\d{1,2})\s*(?:[:.]|টা|বাজে)?\s*(\d{1,2})?""")
        val match = timeRegex.find(normalized) ?: return "কয়টায় অ্যালার্ম দেবো? যেমন বলুন: সকাল ৭টায় অ্যালার্ম দাও।"
        var hour = match.groupValues[1].toIntOrNull() ?: 7
        val minute = match.groupValues[2].toIntOrNull()?.coerceIn(0, 59) ?: 0
        val isPm = normalized.contains("বিকাল") || normalized.contains("সন্ধ্যা") || normalized.contains("রাত") || normalized.contains("pm")
        if (isPm && hour in 1..11) hour += 12
        if (normalized.contains("সকাল") && hour == 12) hour = 0
        hour = hour.coerceIn(0, 23)

        val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
            putExtra(AlarmClock.EXTRA_HOUR, hour)
            putExtra(AlarmClock.EXTRA_MINUTES, minute)
            putExtra(AlarmClock.EXTRA_MESSAGE, "জিনি অ্যালার্ম")
            putExtra(AlarmClock.EXTRA_SKIP_UI, false)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            appContext.startActivity(intent)
            "জি বস, $hour:${minute.toString().padStart(2, '0')} এর অ্যালার্ম সেট করছি।"
        }.getOrElse { "অ্যালার্ম অ্যাপ খোলা যায়নি।" }
    }

    private fun trySetTimer(rawText: String): String {
        val normalized = convertBanglaDigits(rawText.lowercase())
        val num = Regex("""(\d{1,3})""").find(normalized)?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?: return "কত সময়ের টাইমার দেবো? যেমন বলুন: ৫ মিনিটের টাইমার দাও।"
        val isSecond = normalized.contains("সেকেন্ড") || normalized.contains("sec")
        val seconds = if (isSecond) num else num * 60
        val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
            putExtra(AlarmClock.EXTRA_LENGTH, seconds.coerceIn(5, 86400))
            putExtra(AlarmClock.EXTRA_MESSAGE, "জিনি টাইমার")
            putExtra(AlarmClock.EXTRA_SKIP_UI, false)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            appContext.startActivity(intent)
            if (isSecond) "জি বস, $num সেকেন্ডের টাইমার চালু করছি।" else "জি বস, $num মিনিটের টাইমার চালু করছি।"
        }.getOrElse { "টাইমার অ্যাপ খোলা যায়নি।" }
    }

    private fun readClipboardBangla(): String {
        val cb = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val txt = cb?.primaryClip?.getItemAt(0)?.coerceToText(appContext)?.toString()?.trim().orEmpty()
        return if (txt.isBlank()) "ক্লিপবোর্ড এখন খালি আছে।"
        else "ক্লিপবোর্ডে লেখা আছে: ${txt.take(180)}"
    }

    private fun copyToClipboard(text: String) {
        val cb = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cb?.setPrimaryClip(ClipData.newPlainText("ai_operator_voice", text))
    }

    private fun dialOrCallNumber(number: String): String {
        val hasCall = ContextCompat.checkSelfPermission(appContext, Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED
        val action = if (hasCall) Intent.ACTION_CALL else Intent.ACTION_DIAL
        val intent = Intent(action, Uri.parse("tel:$number")).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            appContext.startActivity(intent)
            if (hasCall) "জি বস, $number নম্বরে কল করছি।" else "ডায়ালারে $number নম্বরটি দিয়ে দিয়েছি।"
        }.getOrElse { "কল করা যায়নি।" }
    }

    private fun convertBanglaDigits(input: String): String {
        val map = mapOf(
            '০' to '0', '১' to '1', '২' to '2', '৩' to '3', '৪' to '4',
            '৫' to '5', '৬' to '6', '৭' to '7', '৮' to '8', '৯' to '9'
        )
        return buildString(input.length) {
            input.forEach { append(map[it] ?: it) }
        }
    }
}
