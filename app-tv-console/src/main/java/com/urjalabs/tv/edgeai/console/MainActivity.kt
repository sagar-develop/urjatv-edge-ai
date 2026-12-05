package com.urjalabs.tv.edgeai.console

import android.os.Bundle
import android.util.Log
import android.view.SurfaceView
import android.view.TextureView
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import com.urjalabs.tv.edgeai.RootCause
import com.urjalabs.tv.edgeai.SelfHealAction
import com.urjalabs.tv.edgeai.UrjaQoEListener
import com.urjalabs.tv.edgeai.UrjaTelemetrySnapshot
import com.urjalabs.tv.edgeai.UrjaTvEdgeAi

@OptIn(UnstableApi::class)
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    background = Color(0xFF0B0F17),
                    surface = Color(0xFF131B29),
                    primary = Color(0xFF38BDF8)
                )
            ) {
                Surface(modifier = Modifier.fillMaxSize(), color = Color(0xFF0B0F17)) {
                    UrjaMissionControlScreen(lifecycle)
                }
            }
        }
    }
}

@OptIn(UnstableApi::class)
@Composable
fun UrjaMissionControlScreen(activityLifecycle: Lifecycle) {
    val context = LocalContext.current
    val isTvHardware = remember {
        context.packageManager.hasSystemFeature("android.software.leanback")
    }
    val trackSelector = remember { DefaultTrackSelector(context) }
    val exoPlayer = remember {
        ExoPlayer.Builder(context)
            .setTrackSelector(trackSelector)
            .build().apply {
                setMediaItem(MediaItem.fromUri("https://test-streams.mux.dev/x36xhzz/x36xhzz.m3u8"))
                repeatMode = Player.REPEAT_MODE_ALL
                volume = 0f
                prepare()
                playWhenReady = true
            }
    }
    val engine = remember {
        UrjaTvEdgeAi.attach(
            context = context,
            exoPlayer = exoPlayer,
            trackSelector = trackSelector,
            listener = object : UrjaQoEListener {
                override fun onAnomalyDetected(
                    rootCause: RootCause,
                    anomalyScore: Float,
                    abrStallRisk5s: Float,
                    snapshot: UrjaTelemetrySnapshot
                ) {
                    Log.i("UrjaCallbackDemo", "onAnomalyDetected: cause=${rootCause.name} anomaly=${"%.2f".format(anomalyScore)} stallRisk=${"%.2f".format(abrStallRisk5s)}")
                }

                override fun onPreemptiveAbrChanged(isClamped: Boolean, maxBitrateKbps: Int?, bufferDurationMs: Int) {
                    Log.i("UrjaCallbackDemo", "onPreemptiveAbrChanged: isClamped=$isClamped maxKbps=$maxBitrateKbps bufMs=$bufferDurationMs")
                }

                override fun onSelfHealingTriggered(action: SelfHealAction, totalHealCount: Int) {
                    Log.i("UrjaCallbackDemo", "onSelfHealingTriggered: action=${action.name} count=$totalHealCount")
                }

                override fun onOtlpIncidentReady(otlpProtobuf: ByteArray, diagnosticJson: String, rootCause: RootCause) {
                    Log.i("UrjaCallbackDemo", "onOtlpIncidentReady: bytes=${otlpProtobuf.size} cause=${rootCause.name}")
                }
            }
        )
    }
    val snap by engine.telemetryFlow.collectAsState()

    DisposableEffect(activityLifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_STOP -> exoPlayer.playWhenReady = false
                Lifecycle.Event.ON_START -> {
                    if (exoPlayer.playbackState == Player.STATE_IDLE) {
                        exoPlayer.prepare()
                    }
                    exoPlayer.playWhenReady = true
                }
                else -> Unit
            }
        }
        activityLifecycle.addObserver(observer)
        onDispose {
            activityLifecycle.removeObserver(observer)
            engine.release()
            exoPlayer.release()
        }
    }

    // Strictly sized for 1080p @ 320dpi Google TV (960x540 dp viewport) — zero clipping on any edge!
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 24.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(7.dp)
    ) {
        // Header + D-Pad Fault Simulator Strip
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(0.48f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(
                    text = "UrjaTV-EdgeAI · TV Telemetry & Preemptive QoE",
                    color = Color(0xFFF8FAFC),
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                val halBadge = if (snap.isOemVendorHalActive) "[OEM /vendor HAL]" else "[SDK :urjatvd]"
                Text(
                    text = "$halBadge · UI ${snap.clientUiPid} <-> HAL ${snap.daemonPid} (Seq #${snap.seqNumber}) · INT8 SIMD",
                    color = Color(0xFF94A3B8),
                    fontSize = 9.5.sp,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Box(modifier = Modifier.weight(0.52f)) {
                FaultSimulatorBar(
                    activeMask = snap.activeFaultMask,
                    onSelectMask = { mask -> engine.setFaultSimulationMask(mask) }
                )
            }
        }

        // Root-Cause Banner
        DiagnosticsAlertBanner(snap)

        // Two-Column Body:
        // Left  = Video (142dp) + OpenTelemetry Raw Payload Card + Dedicated Edge-AI Neural Readings Card
        // Right = Media3/HDMI Pipeline Card + Linux /proc Kernel & SQLite Ring Card + Edge-AI Live Action Card
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Left Column
            Column(
                modifier = Modifier.weight(0.48f),
                verticalArrangement = Arrangement.spacedBy(7.dp)
            ) {
                // 1. Live Hardware Video Player
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(142.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color.Black)
                        .border(1.dp, Color(0xFF1E293B), RoundedCornerShape(10.dp))
                ) {
                    AndroidView(
                        factory = { ctx ->
                            if (isTvHardware) {
                                SurfaceView(ctx).also { sv -> exoPlayer.setVideoSurfaceView(sv) }
                            } else {
                                TextureView(ctx).also { tv -> exoPlayer.setVideoTextureView(tv) }
                            }
                        },
                        modifier = Modifier.fillMaxSize()
                    )
                    Text(
                        text = if (snap.abrCapBitrateKbps != null)
                            "PREEMPTIVE CAP: ${snap.abrCapBitrateKbps} kbps"
                        else
                            "ABR UNRESTRICTED (${snap.currentVideoBitrateKbps} kbps)",
                        color = if (snap.abrCapBitrateKbps != null) Color(0xFFFBBF24) else Color(0xFF34D399),
                        fontSize = 9.5.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .background(Color(0xCC0B0F17))
                            .padding(horizontal = 8.dp, vertical = 3.dp)
                    )
                }

                // 2. OpenTelemetry (OTLP) Raw System & Player Payload (Pure raw inputs, no Edge-AI mixed in)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0xFF131B29))
                        .border(1.dp, Color(0xFF1E293B), RoundedCornerShape(10.dp))
                        .padding(horizontal = 10.dp, vertical = 7.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "OpenTelemetry (OTLP) Raw Metrics",
                            color = Color(0xFF94A3B8),
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = if (snap.lastProtobufBytes > 0) "Wire: ${snap.lastProtobufBytes} B Protobuf" else "Deadband Active (0 B)",
                            color = Color(0xFF38BDF8),
                            fontSize = 9.sp,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                    val rawMetricsOtlp = remember(snap.lastOtlpJsonPreview) {
                        if (snap.lastOtlpJsonPreview == "{}") {
                            "90%+ routine nominal heartbeats suppressed — 0 flash/cloud bytes written while system is healthy."
                        } else {
                            // Strip trailing ,"edge_ai":{...} so this box shows purely raw OTLP resource + metrics!
                            val cutIdx = snap.lastOtlpJsonPreview.indexOf(",\"edge_ai\":")
                            val base = if (cutIdx > 0) snap.lastOtlpJsonPreview.substring(0, cutIdx) + "}" else snap.lastOtlpJsonPreview
                            base.replace(",", ", ")
                        }
                    }
                    Text(
                        text = rawMetricsOtlp,
                        color = Color(0xFFCBD5E1),
                        fontSize = 8.2.sp,
                        lineHeight = 10.8.sp,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 4,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                // 3. Dedicated Edge-AI Neural Engine Card (Distinct highlighted card right below OTLP!)
                EdgeAiReadingsCard(snap)
            }

            // Right Column: Media3 Pipeline + Kernel /proc & Circular SQLite Ring Cards
            Column(
                modifier = Modifier.weight(0.52f),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0xFF131B29))
                        .border(1.dp, Color(0xFF1E293B), RoundedCornerShape(10.dp))
                        .padding(horizontal = 12.dp, vertical = 9.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text("Media3 / Codec2 & HDMI Pipeline", color = Color(0xFF38BDF8), fontSize = 11.sp, fontWeight = FontWeight.Bold)
                    MetricLine("Decoder", snap.videoDecoderName)
                    MetricLine("Buffer & Chunk", "${snap.bufferDurationMs} ms (Chunk ${snap.cdnTtfbMs} ms)")
                    MetricLine("Dropped & HDMI", "${snap.droppedVideoFrames} frames  |  ${snap.hdcpStatusLabel}")
                    MetricLine("Wi-Fi & Gateway", "${snap.wifiRssiDbm} dBm  |  GW ${snap.gatewayRttMs} ms")
                }

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0xFF131B29))
                        .border(1.dp, Color(0xFF1E293B), RoundedCornerShape(10.dp))
                        .padding(horizontal = 12.dp, vertical = 9.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text("Linux /proc Kernel Health & Circular SQLite Ring", color = Color(0xFF38BDF8), fontSize = 11.sp, fontWeight = FontWeight.Bold)
                    MetricLine("RAM (Avail / Total)", "${snap.memAvailableMb} MB / ${snap.memTotalMb} MB")
                    MetricLine("App PSS & Slope", "${snap.appPssMb} MB (+${"%.2f".format(snap.pssSlopeMbPerMin)} MB/min)")
                    MetricLine("CPU & SoC Thermal", "${"%.1f".format(snap.cpuUsagePct)}%  |  ${"%.1f".format(snap.socTempCelsius)} C (${snap.thermalStatusName})")
                    MetricLine("Suppressed Logs", "${snap.suppressedHeartbeats} routine ticks ignored")
                    MetricLine("SQLite WAL & Heals", "${snap.sqliteIncidentCount}/500 (${snap.lastProtobufBytes}B)  |  Self-Heals: ${snap.selfHealActionsCount}")
                }
            }
        }
    }
}

@Composable
private fun EdgeAiReadingsCard(snap: UrjaTelemetrySnapshot) {
    val isAlert = snap.anomalyScore >= 0.75f || snap.abrStallRisk5s >= 0.75f
    val borderColor = if (isAlert) Color(0xFFF59E0B) else Color(0xFF22D3EE)
    val bgColor = if (isAlert) Color(0xFF1F1629) else Color(0xFF0E1D2F)
    val actionText = when {
        snap.abrCapBitrateKbps != null && snap.rootCause == RootCause.MEMORY_LEAK_PRESSURE ->
            "CLAMP ABR (${snap.abrCapBitrateKbps} kbps) + CACHE SELF-HEAL"
        snap.abrCapBitrateKbps != null ->
            "PREEMPTIVE ABR CLAMP (${snap.abrCapBitrateKbps} kbps)"
        snap.rootCause == RootCause.MEMORY_LEAK_PRESSURE ->
            "PREEMPTIVE CACHE SELF-HEAL (BEFORE LMKD)"
        isAlert ->
            "DIAGNOSTIC INCIDENT PERSISTED TO OTLP"
        else ->
            "DEADBAND PASS (SUPPRESSING ROUTINE LOGS)"
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(bgColor)
            .border(1.5.dp, borderColor, RoundedCornerShape(10.dp))
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "Urja Edge-AI Neural Readings (INT8 NEON)",
                color = if (isAlert) Color(0xFFFBBF24) else Color(0xFF22D3EE),
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = "Inference: ${snap.inferenceLatencyUs} us",
                color = Color(0xFF34D399),
                fontSize = 9.5.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold
            )
        }

        ScoreBarRow(
            label = "System Anomaly Score",
            score = snap.anomalyScore,
            barColor = if (snap.anomalyScore >= 0.75f) Color(0xFFF59E0B) else Color(0xFF34D399)
        )
        ScoreBarRow(
            label = "5-Sec Stall Risk (ABR)",
            score = snap.abrStallRisk5s,
            barColor = if (snap.abrStallRisk5s >= 0.75f) Color(0xFFF43F5E) else Color(0xFF38BDF8)
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "AI Action",
                color = Color(0xFF94A3B8),
                fontSize = 9.5.sp
            )
            Text(
                text = actionText,
                color = if (isAlert) Color(0xFFFDE047) else Color(0xFFA7F3D0),
                fontSize = 9.5.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun ScoreBarRow(label: String, score: Float, barColor: Color) {
    val clamped = score.coerceIn(0f, 1f)
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            text = label,
            color = Color(0xFFE2E8F0),
            fontSize = 9.5.sp,
            maxLines = 1,
            modifier = Modifier.weight(0.44f)
        )
        Box(
            modifier = Modifier
                .weight(0.38f)
                .height(7.dp)
                .clip(RoundedCornerShape(4.dp))
                .background(Color(0xFF1E293B))
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(clamped.coerceAtLeast(0.03f))
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(4.dp))
                    .background(barColor)
            )
        }
        Text(
            text = "${"%.2f".format(clamped)} (${(clamped * 100).toInt()}%)",
            color = Color.White,
            fontSize = 9.5.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.End,
            maxLines = 1,
            modifier = Modifier.weight(0.18f)
        )
    }
}

@Composable
private fun FaultSimulatorBar(activeMask: Int, onSelectMask: (Int) -> Unit) {
    val buttons = listOf(
        0 to "Nominal",
        1 to "Wi-Fi Jitter",
        2 to "RAM Leak",
        4 to "HDMI HDCP",
        8 to "Thermal 83C"
    )
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        buttons.forEach { (mask, label) ->
            var isFocused by remember { mutableStateOf(false) }
            val selected = activeMask == mask
            val bg = when {
                selected -> Color(0xFF0284C7)
                isFocused -> Color(0xFF283548)
                else -> Color(0xFF1E293B)
            }
            val borderCol = when {
                isFocused -> Color(0xFFFACC15)
                selected -> Color(0xFF38BDF8)
                else -> Color(0xFF334155)
            }
            val borderWidth = if (isFocused) 2.dp else 1.dp

            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(8.dp))
                    .background(bg)
                    .border(borderWidth, borderCol, RoundedCornerShape(8.dp))
                    .semantics { contentDescription = "BTN_FAULT_$mask" }
                    .onFocusChanged { isFocused = it.isFocused }
                    .clickable { onSelectMask(mask) }
                    .padding(vertical = 7.dp, horizontal = 4.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = label,
                    color = Color.White,
                    fontSize = 10.sp,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    fontWeight = if (selected || isFocused) FontWeight.Bold else FontWeight.Medium
                )
            }
        }
    }
}

@Composable
private fun DiagnosticsAlertBanner(snap: UrjaTelemetrySnapshot) {
    val isNominal = snap.rootCause == RootCause.NOMINAL && snap.anomalyScore < 0.75f && snap.abrStallRisk5s < 0.75f
    val borderCol = if (isNominal) Color(0xFF10B981) else Color(0xFFF59E0B)
    val bgCol = if (isNominal) Color(0xFF06281E) else Color(0xFF2B1C08)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(bgCol)
            .border(1.dp, borderCol, RoundedCornerShape(10.dp))
            .padding(horizontal = 12.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(0.66f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(
                text = "Root Cause: ${snap.rootCause.label}",
                color = if (isNominal) Color(0xFF34D399) else Color(0xFFFBBF24),
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = snap.rootCause.remediationHint,
                color = Color(0xFFCBD5E1),
                fontSize = 10.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Text(
            text = "Anomaly: ${"%.2f".format(snap.anomalyScore)}  |  5s Risk: ${"%.2f".format(snap.abrStallRisk5s)}",
            color = Color(0xFFE2E8F0),
            fontSize = 10.5.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.End,
            modifier = Modifier.weight(0.34f)
        )
    }
}

@Composable
private fun MetricLine(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            color = Color(0xFF94A3B8),
            fontSize = 10.sp,
            maxLines = 1,
            modifier = Modifier.weight(0.36f)
        )
        Text(
            text = value,
            color = Color(0xFFF1F5F9),
            fontSize = 10.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Medium,
            textAlign = TextAlign.End,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(0.64f)
        )
    }
}
