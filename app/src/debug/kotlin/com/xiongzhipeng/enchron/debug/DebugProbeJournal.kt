package com.xiongzhipeng.enchron.debug

import java.io.File
import java.io.FileOutputStream
import java.time.Instant
import java.util.Base64

object PlaybackSettlementProbeSignature {
    private val fastChangingFieldPrefixes = listOf(
        "synchronizerTime=",
        "timebaseSourceTime=",
        "timebaseUltimateSourceTime=",
        "lastVideoPTS=",
        "lastVideoDTS=",
        "lastAudioPTS=",
        "enqueuedSampleCount=",
        "acceptedRendererInputCount=",
        "backpressureCount=",
        "audioSampleBufferCount=",
        "audioRendererEnqueuedSampleBufferCount=",
        "displayedFrameObservationCount=",
        "droppedFrames=",
        "totalFrames=",
        "frameDelaySeconds=",
        "enqueueLeadMin=",
        "enqueueLeadLast=",
        "enqueueGapMax=",
        "lateEnqueues=",
        "footprintMB=",
        "availableMB=",
        "surfaceOpacity="
    )

    fun make(fields: List<String>): String {
        return fields
            .filter { field -> fastChangingFieldPrefixes.none { field.startsWith(it) } }
            .joinToString(",")
    }
}

sealed interface DebugProbeRetention {
    data object Diagnostic : DebugProbeRetention
    data object Evidence : DebugProbeRetention
    data class EvidenceSession(val sessionId: String) : DebugProbeRetention
}

private enum class DebugProbeRecordRetention(val wireValue: String) {
    DIAGNOSTIC("diagnostic"),
    EVIDENCE("evidence");

    companion object {
        fun fromWire(value: String): DebugProbeRecordRetention? =
            entries.firstOrNull { it.wireValue == value }
    }
}

private data class DebugProbeRecord(
    val sequence: Long,
    val retention: DebugProbeRecordRetention,
    val session: String?,
    val line: String
) {
    val byteCount: Int
        get() = line.toByteArray(Charsets.UTF_8).size
}

private data class LoadedDebugProbeState(
    val records: MutableList<DebugProbeRecord>,
    val currentSession: String?,
    val nextSequence: Long,
    val byteCount: Int
)

class DebugProbeJournal(
    private val configuration: Configuration
) {
    data class Configuration(
        val file: File,
        val byteLimit: Int,
        val compactionTarget: Int,
        val now: () -> Instant = { Instant.now() },
        val retainsLoadedEvidence: Boolean = true
    ) {
        val diagnosticFloor: Int
            get() = compactionTarget / 4
    }

    data class Status(
        val byteLimit: Int,
        val fileBytes: Int,
        val peakFileBytes: Int,
        val compactionCount: Int,
        val evidenceOverflowed: Boolean,
        val writeFailed: Boolean
    )

    private val records: MutableList<DebugProbeRecord>
    private var currentSession: String?
    private var nextSequence: Long
    var status: Status
        private set

    init {
        require(configuration.byteLimit > 0)
        require(configuration.compactionTarget > 0)
        require(configuration.compactionTarget <= configuration.byteLimit)
        val loaded = loadRecords(configuration.file, configuration.retainsLoadedEvidence)
        records = loaded.records
        currentSession = loaded.currentSession
        nextSequence = loaded.nextSequence
        status = Status(
            byteLimit = configuration.byteLimit,
            fileBytes = loaded.byteCount,
            peakFileBytes = 0,
            compactionCount = 0,
            evidenceOverflowed = false,
            writeFailed = false
        )
        if (loaded.byteCount > configuration.byteLimit) {
            compactToTarget()
        }
        status = status.copy(peakFileBytes = status.fileBytes)
    }

    @Synchronized
    fun record(fact: String, retention: DebugProbeRetention) {
        val session: String?
        val storedRetention: DebugProbeRecordRetention
        when (retention) {
            DebugProbeRetention.Diagnostic -> {
                session = currentSession
                storedRetention = DebugProbeRecordRetention.DIAGNOSTIC
            }
            DebugProbeRetention.Evidence -> {
                session = currentSession
                storedRetention = DebugProbeRecordRetention.EVIDENCE
            }
            is DebugProbeRetention.EvidenceSession -> {
                if (currentSession != retention.sessionId) {
                    records.clear()
                    currentSession = retention.sessionId
                    rewriteFile()
                }
                session = retention.sessionId
                storedRetention = DebugProbeRecordRetention.EVIDENCE
            }
        }
        val rec = makeRecord(fact, storedRetention, session)
        val projectedBytes = status.fileBytes + rec.byteCount
        if (projectedBytes <= configuration.byteLimit) {
            records.add(rec)
            appendRecord(rec)
            return
        }
        if (storedRetention == DebugProbeRecordRetention.EVIDENCE) {
            val evidenceBytes = records
                .filter { it.retention == DebugProbeRecordRetention.EVIDENCE }
                .sumOf { it.byteCount } + rec.byteCount
            if (evidenceBytes > configuration.byteLimit) {
                status = status.copy(evidenceOverflowed = true)
                return
            }
        }
        records.add(rec)
        compactToTarget()
    }

    private fun makeRecord(
        fact: String,
        retention: DebugProbeRecordRetention,
        session: String?
    ): DebugProbeRecord {
        val seq = nextSequence
        nextSequence += 1L
        val singleLineFact = fact.replace("\r", " ").replace("\n", " ")
        val sessionToken = session?.let { encodeSession(it) } ?: "none"
        val line = "${configuration.now()} probeSequence=$seq probeRetention=${retention.wireValue} probeSession=$sessionToken $singleLineFact\n"
        return DebugProbeRecord(
            sequence = seq,
            retention = retention,
            session = session,
            line = line
        )
    }

    private fun appendRecord(record: DebugProbeRecord) {
        val bytes = record.line.toByteArray(Charsets.UTF_8)
        val nextBytes = status.fileBytes + bytes.size
        status = status.copy(
            fileBytes = nextBytes,
            peakFileBytes = maxOf(status.peakFileBytes, nextBytes)
        )
        runCatching {
            configuration.file.parentFile?.mkdirs()
            FileOutputStream(configuration.file, true).use { fos ->
                fos.write(bytes)
            }
        }.onFailure {
            status = status.copy(writeFailed = true)
        }
    }

    private fun compactToTarget() {
        var evidence = records.filter { it.retention == DebugProbeRecordRetention.EVIDENCE }
        var evidenceBytes = evidence.sumOf { it.byteCount }
        if (evidenceBytes > configuration.compactionTarget) {
            status = status.copy(evidenceOverflowed = true)
            val kept = mutableListOf<DebugProbeRecord>()
            var keptBytes = 0
            for (rec in evidence.asReversed()) {
                if (keptBytes + rec.byteCount > configuration.compactionTarget) continue
                kept.add(rec)
                keptBytes += rec.byteCount
            }
            evidence = kept.asReversed()
            evidenceBytes = keptBytes
        }
        val target = minOf(
            configuration.byteLimit,
            maxOf(configuration.compactionTarget, evidenceBytes + configuration.diagnosticFloor)
        )
        val selectedSequences = evidence.map { it.sequence }.toHashSet()
        var selectedBytes = evidenceBytes
        for (rec in records.asReversed()) {
            if (rec.retention != DebugProbeRecordRetention.DIAGNOSTIC) continue
            if (selectedBytes + rec.byteCount > target) continue
            selectedSequences.add(rec.sequence)
            selectedBytes += rec.byteCount
        }
        val retained = records.filter { it.sequence in selectedSequences }
        records.clear()
        records.addAll(retained)
        status = status.copy(compactionCount = status.compactionCount + 1)
        rewriteFile()
    }

    private fun rewriteFile() {
        val sb = StringBuilder()
        for (rec in records) {
            sb.append(rec.line)
        }
        val bytes = sb.toString().toByteArray(Charsets.UTF_8)
        if (bytes.size > configuration.byteLimit) {
            status = status.copy(evidenceOverflowed = true)
            return
        }
        status = status.copy(
            fileBytes = bytes.size,
            peakFileBytes = maxOf(status.peakFileBytes, bytes.size)
        )
        runCatching {
            configuration.file.parentFile?.mkdirs()
            configuration.file.writeBytes(bytes)
        }.onFailure {
            status = status.copy(writeFailed = true)
        }
    }

    companion object {
        private fun loadRecords(file: File, retainsEvidence: Boolean): LoadedDebugProbeState {
            if (!file.exists()) {
                return LoadedDebugProbeState(mutableListOf(), null, 0L, 0)
            }
            val data = runCatching { file.readBytes() }.getOrNull()
                ?: return LoadedDebugProbeState(mutableListOf(), null, 0L, 0)
            val text = String(data, Charsets.UTF_8)
            var nextLegacySeq = 0L
            val parsed = mutableListOf<DebugProbeRecord>()
            for (rawLine in text.split('\n')) {
                if (rawLine.isEmpty()) continue
                val line = "$rawLine\n"
                val tokens = rawLine.split(' ')
                val seq = tokens.firstOrNull { it.startsWith("probeSequence=") }
                    ?.removePrefix("probeSequence=")
                    ?.toLongOrNull()
                    ?: nextLegacySeq
                nextLegacySeq = maxOf(nextLegacySeq, seq + 1L)
                val storedRet = tokens.firstOrNull { it.startsWith("probeRetention=") }
                    ?.removePrefix("probeRetention=")
                    ?.let { DebugProbeRecordRetention.fromWire(it) }
                    ?: DebugProbeRecordRetention.DIAGNOSTIC
                val session = tokens.firstOrNull { it.startsWith("probeSession=") }
                    ?.removePrefix("probeSession=")
                    ?.let { decodeSession(it) }
                if (retainsEvidence) {
                    parsed.add(DebugProbeRecord(seq, storedRet, session, line))
                } else {
                    parsed.add(
                        DebugProbeRecord(
                            sequence = seq,
                            retention = DebugProbeRecordRetention.DIAGNOSTIC,
                            session = null,
                            line = line.replace(" probeRetention=evidence ", " probeRetention=diagnostic ")
                        )
                    )
                }
            }
            val lastSession = if (retainsEvidence) {
                parsed.asReversed().firstNotNullOfOrNull { it.session }
            } else {
                null
            }
            return LoadedDebugProbeState(parsed, lastSession, nextLegacySeq, data.size)
        }

        private fun encodeSession(session: String): String =
            Base64.getEncoder().encodeToString(session.toByteArray(Charsets.UTF_8))

        private fun decodeSession(token: String): String? {
            if (token == "none") return null
            return runCatching {
                String(Base64.getDecoder().decode(token), Charsets.UTF_8)
            }.getOrNull()
        }
    }
}
