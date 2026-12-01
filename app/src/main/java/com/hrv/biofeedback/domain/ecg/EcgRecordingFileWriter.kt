package com.hrv.biofeedback.domain.ecg

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class EcgRecordingResult(
    val file: File?,
    val uri: Uri?,
    val fileName: String,
    val firstSampleTimestampNanos: Long,
    val writtenSampleCount: Long
)

class EcgRecordingFileWriter(
    private val legacyDirectory: File?,
    private val appContext: Context?
) {
    constructor(ecgDataDirectory: File) : this(
        legacyDirectory = ecgDataDirectory,
        appContext = null
    )

    constructor(context: Context) : this(
        legacyDirectory = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            "HRVBioFeedback\\ecg_data"
        ),
        appContext = context.applicationContext
    )

    private val timing = EcgTimeIndex(EcgModeConfig.DEFAULT_SAMPLE_RATE_HZ)

    private var output: FileOutputStream? = null
    private var outputDescriptor: ParcelFileDescriptor? = null
    private var file: File? = null
    private var uri: Uri? = null
    private var fileName: String? = null
    private var lastWrittenSampleIndex: Long? = null
    private var lastWrittenTimestampNanos: Long? = null
    private var writtenSampleCount = 0L
    private var recordingActive = false

    val isRecording: Boolean
        get() = recordingActive

    fun start(snapshot: EcgBufferSnapshot, recordStartMillis: Long): EcgRecordingResult {
        check(!recordingActive) { "ECG recording is already active" }

        val baseName = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)
            .format(Date(recordStartMillis))
        val target = try {
            createRecordingTarget(baseName)
        } catch (t: Throwable) {
            throw IllegalStateException("Unable to create ECG recording file", t)
        }
        val stream = target.stream

        try {
            val oldest = snapshot.samples.firstOrNull()
                ?: throw IllegalStateException("ECG buffer is empty")
            writeHeader(stream, oldest.timestampNanos)
            writeRetroactiveSnapshot(stream, snapshot)

            val newest = snapshot.samples.last()
            output = stream
            outputDescriptor = target.descriptor
            file = target.file
            uri = target.uri
            fileName = target.fileName
            lastWrittenSampleIndex = newest.sampleIndex
            lastWrittenTimestampNanos = newest.timestampNanos
            recordingActive = true

            return EcgRecordingResult(
                file = file,
                uri = uri,
                fileName = target.fileName,
                firstSampleTimestampNanos = oldest.timestampNanos,
                writtenSampleCount = writtenSampleCount
            )
        } catch (t: Throwable) {
            runCatching { stream.close() }
            runCatching { target.descriptor?.close() }
            runCatching { target.file?.delete() }
            val context = appContext
            if (target.uri != null && context != null) {
                runCatching { context.contentResolver.delete(target.uri, null, null) }
            }
            throw IllegalStateException("Unable to initialize ECG recording", t)
        }
    }

    fun appendLive(sample: EcgBufferSample) {
        val stream = checkNotNull(output) { "ECG recording is not active" }
        check(recordingActive) { "ECG recording is not active" }

        val previousIndex = lastWrittenSampleIndex
        val previousTimestamp = lastWrittenTimestampNanos
        if (previousIndex != null &&
            previousTimestamp != null &&
            sample.sampleIndex == previousIndex + 1
        ) {
            val discontinuity = timing.discontinuityBetween(
                previousSampleIndex = previousIndex,
                previousTimestampNanos = previousTimestamp,
                nextTimestampNanos = sample.timestampNanos
            )
            if (discontinuity != null) {
                writeZeroSamples(stream, discontinuity.missingSampleCount)
            }
        } else if (previousIndex != null && sample.sampleIndex > previousIndex + 1) {
            val indexGap = (sample.sampleIndex - previousIndex - 1).toInt()
            val timingGap = previousTimestamp?.let {
                timing.missingSamplesBetween(it, sample.timestampNanos)
            } ?: 0
            writeZeroSamples(stream, maxOf(indexGap, timingGap))
        }

        writeSample(stream, sample.voltage)
        lastWrittenSampleIndex = sample.sampleIndex
        lastWrittenTimestampNanos = sample.timestampNanos
        stream.flush()
    }

    fun stop(): EcgRecordingResult {
        check(recordingActive) { "ECG recording is not active" }
        val stream = checkNotNull(output)
        val recordingFile = file
        val recordingUri = uri
        val recordingName = checkNotNull(fileName)
        val firstTimestamp = checkNotNull(lastFirstTimestamp)

        return try {
            stream.flush()
            stream.fd.sync()
            stream.close()
            outputDescriptor?.close()

            if (recordingUri != null &&
                appContext != null &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
            ) {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }
                appContext.contentResolver.update(recordingUri, values, null, null)
            }

            EcgRecordingResult(
                file = recordingFile,
                uri = recordingUri,
                fileName = recordingName,
                firstSampleTimestampNanos = firstTimestamp,
                writtenSampleCount = writtenSampleCount
            )
        } catch (t: Throwable) {
            throw IllegalStateException("Unable to finalize ECG recording", t)
        } finally {
            output = null
            outputDescriptor = null
            file = null
            uri = null
            fileName = null
            lastWrittenSampleIndex = null
            lastWrittenTimestampNanos = null
            lastFirstTimestamp = null
            writtenSampleCount = 0
            recordingActive = false
        }
    }

    private var lastFirstTimestamp: Long? = null

    private fun writeHeader(stream: FileOutputStream, polarTimestampNanos: Long) {
        val unixTimestampMillis =
            EcgTimeIndex.polarTimestampNanosToUnixMillis(polarTimestampNanos)
        val bytes = ByteBuffer.allocate(8)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putLong(unixTimestampMillis)
            .array()
        stream.write(bytes)
        lastFirstTimestamp = polarTimestampNanos
        writtenSampleCount = 0
    }

    private fun writeRetroactiveSnapshot(
        stream: FileOutputStream,
        snapshot: EcgBufferSnapshot
    ) {
        val gapsByAfterIndex = snapshot.discontinuities.associateBy {
            it.afterSampleIndex
        }

        for (sample in snapshot.samples) {
            gapsByAfterIndex[sample.sampleIndex]?.let { gap ->
                writeZeroSamples(stream, gap.missingSampleCount)
            }
            writeSample(stream, sample.voltage)
        }
    }

    private fun writeZeroSamples(stream: FileOutputStream, count: Int) {
        if (count <= 0) return
        val chunk = Ecg24Bit.encodeLittleEndian(0)
        val blockSize = minOf(count, 4096)
        val block = ByteArray(blockSize * Ecg24Bit.BYTE_COUNT)
        repeat(blockSize) { offset ->
            val position = offset * Ecg24Bit.BYTE_COUNT
            block[position] = chunk[0]
            block[position + 1] = chunk[1]
            block[position + 2] = chunk[2]
        }
        var remaining = count
        while (remaining > 0) {
            val bytesToWrite = minOf(blockSize, remaining)
            stream.write(block, 0, bytesToWrite * Ecg24Bit.BYTE_COUNT)
            writtenSampleCount += bytesToWrite
            remaining -= bytesToWrite
        }
    }

    private fun writeSample(stream: FileOutputStream, voltage: Int) {
        stream.write(Ecg24Bit.encodeLittleEndian(voltage))
        writtenSampleCount++
    }

    private fun createRecordingTarget(baseName: String): RecordingTarget {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && appContext != null) {
            return createMediaStoreRecording(baseName)
        }
        return createLegacyFileRecording(baseName)
    }

    private fun createLegacyFileRecording(baseName: String): RecordingTarget {
        ensureLegacyStoragePermission()
        val directory = checkNotNull(legacyDirectory) {
            "ECG recording directory is not configured"
        }
        if (!directory.exists() &&
            !directory.mkdirs()
        ) {
            throw IllegalStateException("Unable to create ECG data directory")
        }
        if (!directory.isDirectory) {
            throw IllegalStateException("ECG data path is not a directory")
        }

        val recordingFile = nextAvailableLegacyFile(baseName, directory)
        val stream = FileOutputStream(recordingFile, false)
        return RecordingTarget(
            fileName = recordingFile.name,
            file = recordingFile,
            uri = null,
            stream = stream,
            descriptor = null
        )
    }

    private fun ensureLegacyStoragePermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) return
        val context = appContext ?: return
        val hasWritePermission = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.WRITE_EXTERNAL_STORAGE
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasWritePermission) {
            throw IllegalStateException(
                "Storage permission is required to write ECG files to Downloads on Android 8/9"
            )
        }
    }

    private fun nextAvailableLegacyFile(baseName: String, directory: File): File {
        var suffix = 1
        while (true) {
            val candidateName = if (suffix == 1) {
                "$baseName.bin"
            } else {
                "$baseName ($suffix).bin"
            }
            val candidate = File(directory, candidateName)
            if (!candidate.exists()) {
                return candidate
            }
            suffix++
        }
    }

    private fun createMediaStoreRecording(baseName: String): RecordingTarget {
        val context = checkNotNull(appContext)
        val resolver = context.contentResolver
        var suffix = 1
        while (true) {
            val candidateName = if (suffix == 1) {
                "$baseName.bin"
            } else {
                "$baseName ($suffix).bin"
            }
            if (mediaStoreFileExists(candidateName)) {
                suffix++
                continue
            }

            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, candidateName)
                put(MediaStore.MediaColumns.MIME_TYPE, ECG_MIME_TYPE)
                put(MediaStore.MediaColumns.RELATIVE_PATH, DOWNLOADS_ECG_RELATIVE_PATH)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val createdUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("Unable to allocate ECG media-store file")
            try {
                val descriptor = resolver.openFileDescriptor(createdUri, "w")
                    ?: throw IllegalStateException("Unable to open ECG media-store descriptor")
                val stream = FileOutputStream(descriptor.fileDescriptor)
                return RecordingTarget(
                    fileName = candidateName,
                    file = null,
                    uri = createdUri,
                    stream = stream,
                    descriptor = descriptor
                )
            } catch (t: Throwable) {
                runCatching { resolver.delete(createdUri, null, null) }
                throw t
            }
        }
    }

    private fun mediaStoreFileExists(fileName: String): Boolean {
        val context = checkNotNull(appContext)
        val resolver = context.contentResolver
        val projection = arrayOf(MediaStore.MediaColumns._ID)
        val selection = "${MediaStore.MediaColumns.RELATIVE_PATH}=? AND " +
            "${MediaStore.MediaColumns.DISPLAY_NAME}=?"
        val args = arrayOf(DOWNLOADS_ECG_RELATIVE_PATH, fileName)
        resolver.query(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            projection,
            selection,
            args,
            null
        )?.use { cursor ->
            return cursor.moveToFirst()
        }
        return false
    }

    private data class RecordingTarget(
        val fileName: String,
        val file: File?,
        val uri: Uri?,
        val stream: FileOutputStream,
        val descriptor: ParcelFileDescriptor?
    )

    companion object {
        private const val ECG_MIME_TYPE = "application/octet-stream"
        private val DOWNLOADS_ECG_RELATIVE_PATH =
            "${Environment.DIRECTORY_DOWNLOADS}/HRVBioFeedback/ecg_data/"
    }
}
