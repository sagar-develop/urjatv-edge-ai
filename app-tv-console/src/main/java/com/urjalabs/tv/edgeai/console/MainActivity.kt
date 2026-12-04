package com.urjalabs.tv.edgeai.console

import android.os.Bundle
import android.view.SurfaceView
import android.view.TextureView
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import com.urjalabs.tv.edgeai.RootCause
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
                    UrjaMissionControlScreen()
                }
            }
        }
    }
}

@OptIn(UnstableApi::class)
@Composable
fun UrjaMissionControlScreen() {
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
    val engine = remember { UrjaTvEdgeAi.attach(context, exoPlayer, trackSelector) }
    val snap by engine.telemetryFlow.collectAsState()

    DisposableEffect(Unit) {
        onDispose {
            engine.release()
            exoPlayer.release()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .navigationBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // Header
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = "UrjaTV-EdgeAI · Android TV Telemetry & Preemptive QoE",
                color = Color(0xFFF8FAFC),
                fontSize = 16.5.sp,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = "${snap.siliconTier.badge}  |  UI PID ${snap.clientUiPid} <-> Daemon PID ${snap.daemonPid} (SeqLock #${snap.seqNumber})",
                color = Color(0xFF94A3B8),
                fontSize = 10.5.sp,
                fontFamily = FontFamily.Monospace
            )
        }

        // D-Pad & Touch Fault Simulator Strip
        FaultSimulatorBar(
            activeMask = snap.activeFaultMask,
            onSelectMask = { mask -> engine.setFaultSimulationMask(mask) }
        )

        // Root-Cause & Edge-AI Score Banner
        DiagnosticsAlertBanner(snap)

        // Live Video Plane + Media3 Preemptive ABR Card
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Box(
                modifier = Modifier
                    .weight(0.44f)
                    .height(156.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color.Black)
                    .border(1.dp, Color(0xFF1E293B), RoundedCornerShape(10.dp))
            ) {
                AndroidView(
                    factory = { ctx ->
                        if (isTvHardware) {
                            // Zero-copy SurfaceView hardware video plane for TV / Widevine L1
                            SurfaceView(ctx).also { sv -> exoPlayer.setVideoSurfaceView(sv) }
                        } else {
                            // TextureView on non-TV emulator so debug screenshots capture live video frames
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
                        .padding(horizontal = 6.dp, vertical = 3.dp)
                )
            }

            Column(
                modifier = Modifier
                    .weight(0.56f)
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(0xFF131B29))
                    .border(1.dp, Color(0xFF1E293B), RoundedCornerShape(10.dp))
                    .padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                Text("Media3 / Codec2 & HDMI", color = Color(0xFF38BDF8), fontSize = 11.5.sp, fontWeight = FontWeight.Bold)
                MetricLine("Decoder", snap.videoDecoderName)
                MetricLine("Buffer", "${snap.bufferDurationMs} ms (Chunk ${snap.cdnTtfbMs} ms)")
                MetricLine("Dropped", "${snap.droppedVideoFrames} frames")
                MetricLine("HDMI Link", snap.hdcpStatusLabel)
                MetricLine("Wi-Fi / GW", "${snap.wifiRssiDbm} dBm | ${snap.gatewayRttMs} ms")
            }
        }

        // Kernel /proc Health + Circular SQLite OTLP Protobuf Pipeline
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(Color(0xFF131B29))
                .border(1.dp, Color(0xFF1E293B), RoundedCornerShape(10.dp))
                .padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Text("Linux /proc Kernel Health & Circular SQLite OTLP Pipeline", color = Color(0xFF38BDF8), fontSize = 11.5.sp, fontWeight = FontWeight.Bold)
            MetricLine("RAM (Avail / Total)", "${snap.memAvailableMb} MB / ${snap.memTotalMb} MB")
            MetricLine("App PSS & Slope", "${snap.appPssMb} MB (+${"%.2f".format(snap.pssSlopeMbPerMin)} MB/min)")
            MetricLine("CPU & SoC Thermal", "${"%.1f".format(snap.cpuUsagePct)}% | ${"%.1f".format(snap.socTempCelsius)} C (${snap.thermalStatusName})")
            MetricLine("INT8 Latency & Filter", "${snap.inferenceLatencyUs} us | Suppressed: ${snap.suppressedHeartbeats}")
            MetricLine("Circular SQLite Ring", "${snap.sqliteIncidentCount}/500 rows (${snap.lastProtobufBytes}B Proto) | Heals: ${snap.selfHealActionsCount}")
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = "OTLP JSON: ${snap.lastOtlpJsonPreview}",
                color = Color(0xFF64748B),
                fontSize = 9.sp,
                fontFamily = FontFamily.Monospace,
                maxLines = 2
            )
        }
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
        horizontalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        buttons.forEach { (mask, label) ->
            val selected = activeMask == mask
            val bg = if (selected) Color(0xFF0284C7) else Color(0xFF1E293B)
            val borderCol = if (selected) Color(0xFF38BDF8) else Color(0xFF334155)
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(8.dp))
                    .background(bg)
                    .border(1.dp, borderCol, RoundedCornerShape(8.dp))
                    .semantics { contentDescription = "BTN_FAULT_$mask" }
                    .focusable()
                    .clickable { onSelectMask(mask) }
                    .padding(vertical = 8.dp, horizontal = 3.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = label,
                    color = Color.White,
                    fontSize = 10.sp,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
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

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(bgCol)
            .border(1.dp, borderCol, RoundedCornerShape(10.dp))
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        Text(
            text = "Root Cause: ${snap.rootCause.label}",
            color = if (isNominal) Color(0xFF34D399) else Color(0xFFFBBF24),
            fontSize = 12.5.sp,
            fontWeight = FontWeight.Bold
        )
        Text(
            text = "Edge-AI Anomaly: ${"%.2f".format(snap.anomalyScore)}   |   5s Stall Risk: ${"%.2f".format(snap.abrStallRisk5s)}",
            color = Color(0xFFE2E8F0),
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.SemiBold
        )
        Text(
            text = snap.rootCause.remediationHint,
            color = Color(0xFFCBD5E1),
            fontSize = 10.5.sp
        )
    }
}

@Composable
private fun MetricLine(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.Top
    ) {
        Text(
            text = label,
            color = Color(0xFF94A3B8),
            fontSize = 10.sp,
            modifier = Modifier.weight(0.40f)
        )
        Text(
            text = value,
            color = Color(0xFFF1F5F9),
            fontSize = 10.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Medium,
            textAlign = TextAlign.End,
            modifier = Modifier.weight(0.60f)
        )
    }
}
