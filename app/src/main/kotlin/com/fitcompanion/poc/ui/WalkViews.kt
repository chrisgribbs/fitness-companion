package com.fitcompanion.poc.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Hiking
import androidx.compose.material.icons.rounded.Flag
import androidx.compose.material.icons.rounded.Photo
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.fitcompanion.poc.AppController
import com.fitcompanion.poc.data.TrailPhotos
import com.fitcompanion.poc.data.WalkPresets
import com.fitcompanion.poc.ui.theme.ChoiceChip
import com.fitcompanion.poc.ui.theme.Eyebrow
import com.fitcompanion.poc.ui.theme.GhostButton
import com.fitcompanion.poc.ui.theme.Palette
import com.fitcompanion.poc.ui.theme.SportCard
import com.fitcompanion.poc.ui.theme.Tag
import com.fitcompanion.poc.ui.theme.VoltButton
import kotlinx.coroutines.launch

/** One built-in walk, ready to start as a virtual journey. */
@Composable
fun PresetCard(app: AppController, p: WalkPresets.Preset, onStarted: () -> Unit) {
    var runs by remember { mutableStateOf(false) }
    var walks by remember { mutableStateOf(true) }
    val already = app.challenges.any { it.presetId == p.id }
    SportCard(brush = Palette.VoltGlow) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.Hiking, null, tint = Palette.Bg)
            Spacer(Modifier.width(8.dp))
            Eyebrow("Sunshine Coast walk", Palette.Bg, Modifier.weight(1f))
            if (already) Tag("STARTED", Palette.Bg)
        }
        Text(p.name.uppercase(), style = MaterialTheme.typography.headlineMedium, color = Palette.Bg)
        Text(p.description, style = MaterialTheme.typography.bodyMedium, color = Palette.Bg)
        Text("${kmNumber(p.routeMeters)} km along the mapped path · ${p.milestones.size} landmarks" +
            (if (p.officialKm > 0) " · officially about ${"%.1f".format(p.officialKm)} km" else ""),
            style = MaterialTheme.typography.titleSmall, color = Palette.Bg)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            // On the lime card: on = black with lime text and a tick; off = faint outline-style pill with dark text.
            ChoiceChip("Walks", walks, { walks = !walks }, accent = Palette.Bg, selectedText = Palette.Volt,
                unselectedBg = Palette.Bg.copy(alpha = 0.12f), unselectedText = Palette.Bg)
            ChoiceChip("Runs", runs, { runs = !runs }, accent = Palette.Bg, selectedText = Palette.Volt,
                unselectedBg = Palette.Bg.copy(alpha = 0.12f), unselectedText = Palette.Bg)
        }
        Text(if (!runs && !walks) "Pick walks, runs or both." else "Your Fitbit ${listOfNotNull(if (walks) "walks" else null, if (runs) "runs" else null).joinToString(" and ")} from today move you along the trail, wherever you actually walk.",
            style = MaterialTheme.typography.bodySmall, color = Palette.Bg)
        Box(Modifier.clip(RoundedCornerShape(50)).background(Palette.Bg)) {
            GhostButton(if (already) "Start again (new copy)" else "Start this walk", icon = Icons.Rounded.Flag, color = Palette.Volt,
                enabled = runs || walks, onClick = { app.addPreset(p, runs, walks); onStarted() })
        }
    }
}

/** "What it looks like here": a nearby photo for a point on the trail. */
@Composable
fun TrailPhotoPanel(app: AppController, lat: Double, lon: Double, label: String) {
    var photo by remember(lat, lon) { mutableStateOf<TrailPhotos.Photo?>(null) }
    var loading by remember(lat, lon) { mutableStateOf(false) }
    var asked by remember(lat, lon) { mutableStateOf(false) }
    var index by remember(lat, lon) { mutableStateOf(0) }
    val scope = rememberCoroutineScope()
    // The stage's name (without "(start)" etc.) lets Openverse find photos of the place by name.
    val place = label.replace(Regex("\\(.*?\\)"), "").trim().takeIf { it.isNotBlank() && !it.equals("You are here", true) }
    fun load(i: Int) = scope.launch {
        asked = true; loading = true
        photo = app.photoAt(lat, lon, app.hasMapsKey, place, i) ?: photo; loading = false
    }
    // Rounded to ~100 m so a tiny step forward doesn't fetch a new picture.
    LaunchedEffect("%.3f,%.3f".format(lat, lon), app.hasMapsKey) { index = 0; load(0) }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Eyebrow("What it looks like here · $label")
        val p = photo
        if (p != null) {
            Image(p.bitmap.asImageBitmap(), p.title ?: label, contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxWidth().aspectRatio(16f / 10f).clip(RoundedCornerShape(18.dp)))
            Text(listOfNotNull(
                p.distanceMeters?.let { "About ${meters(it)} from your spot" },
                if (p.source == TrailPhotos.Source.STREET_VIEW) null else p.title,
                p.source.label,
            ).joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = Palette.TextDim)
            Text(p.credit, style = MaterialTheme.typography.labelSmall, color = Palette.TextDim)
            if (p.count > 1) GhostButton(if (loading) "Loading…" else "Next photo (${p.index + 1} of ${p.count})", icon = Icons.Rounded.Photo,
                onClick = { index = p.index + 1; load(index) }, enabled = !loading)
        } else {
            Box(Modifier.fillMaxWidth().aspectRatio(16f / 7f).clip(RoundedCornerShape(18.dp)).background(Palette.SurfaceHigh).padding(16.dp),
                contentAlignment = Alignment.Center) {
                Text(when {
                    loading || !asked -> "Finding photos near $label…"
                    else -> "No photos of this spot found on Wikimedia, Wikipedia or Openverse." + if (!app.hasMapsKey) " A Google Street View key in Setup can fill the gaps." else ""
                }, style = MaterialTheme.typography.bodyMedium, color = Palette.TextDim)
            }
        }
        Text("To find photos, only this point on the trail and its name are sent (to Wikimedia, Wikipedia and Openverse${if (app.hasMapsKey) ", and Google" else ""}), never your real location or health data.",
            style = MaterialTheme.typography.labelSmall, color = Palette.TextDim)
    }
}

/** Optional: your own Google Street View key, for photos where Wikimedia has none. */
@Composable
fun MapsKeyCard(app: AppController) {
    val scope = rememberCoroutineScope()
    var open by remember { mutableStateOf(false) }
    var key by remember { mutableStateOf("") }
    SportCard {
        Eyebrow("Trail photos")
        Text(if (app.hasMapsKey) "Street View is on" else "Free photos are on", style = MaterialTheme.typography.titleLarge)
        Text("Walks show public photos from Wikimedia Commons (free, no setup). Optionally add your own Google key to fill gaps with Street View.",
            style = MaterialTheme.typography.bodyMedium, color = Palette.TextDim)
        app.mapsKeyMessage?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = if (it.startsWith("Not")) Palette.Heart else Palette.Good) }
        if (app.hasMapsKey) {
            GhostButton("Remove Google key", color = Palette.Heart, onClick = { app.removeMapsKey() })
        } else if (!open) {
            GhostButton("Set up Street View (optional)", onClick = { open = true })
        } else {
            listOf(
                "1. In Google Cloud Console (the same project as before is fine), go to APIs & Services → Library and enable \"Street View Static API\".",
                "2. Billing must be on for the project. Google gives 10,000 Street View images a month free; this app uses a handful a day.",
                "3. APIs & Services → Credentials → Create credentials → API key.",
                "4. Edit the key: Application restriction \"Android apps\", add package com.fitcompanion.poc with SHA-1 69:CE:07:EE:12:92:C7:22:4D:7E:1F:44:AB:D7:5E:36:28:70:71:83.",
                "5. API restriction: \"Restrict key\" → only Street View Static API.",
                "6. Optional safety net: Quotas → set Street View Static API to e.g. 300 requests per day.",
                "7. Copy the key and paste it below yourself. It's encrypted on this phone and only ever sent to Google.",
            ).forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
            OutlinedTextField(key, { key = it }, Modifier.fillMaxWidth(), singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                placeholder = { Text("Paste your API key", color = Palette.TextDim) },
                colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = Palette.Volt, unfocusedBorderColor = Palette.Outline),
                shape = RoundedCornerShape(16.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                VoltButton("Test & save", onClick = { scope.launch { app.saveMapsKey(key); if (app.hasMapsKey) { key = ""; open = false } } }, enabled = key.isNotBlank())
                GhostButton("Cancel", onClick = { open = false; key = "" })
            }
        }
    }
}


/** Setup: climb from terrain maps on/off. */
@Composable
fun TerrainSettingCard(app: AppController) {
    SportCard {
        Eyebrow("Climb accuracy")
        Text(if (app.terrainEnabled == true) "Terrain map is on" else "Terrain map is off", style = MaterialTheme.typography.titleLarge)
        Text("With it on, climb comes from ground heights along your GPS routes (Queensland Government LiDAR, or a 90 m global model elsewhere) " +
            "instead of rough phone GPS altitude. Only route map coordinates are sent; no times, name or health data.",
            style = MaterialTheme.typography.bodyMedium, color = Palette.TextDim)
        if (app.terrainBusy) Text("Looking up terrain for your routes…", style = MaterialTheme.typography.bodySmall, color = Palette.Volt)
        if (app.terrainEnabled == true) GhostButton("Turn off", onClick = { app.setTerrain(false) })
        else VoltButton("Turn on terrain map", onClick = { app.setTerrain(true) })
    }
}

/** Permissions walk auto-detect needs: motion (to notice walking and count steps), notifications, and GPS for tracking. */
private fun walkDetectPermissions(): Array<String> = buildList {
    if (android.os.Build.VERSION.SDK_INT >= 29) add(android.Manifest.permission.ACTIVITY_RECOGNITION)
    if (android.os.Build.VERSION.SDK_INT >= 33) add(android.Manifest.permission.POST_NOTIFICATIONS)
    add(android.Manifest.permission.ACCESS_FINE_LOCATION)
    add(android.Manifest.permission.ACCESS_COARSE_LOCATION)
}.toTypedArray()

@Composable
fun rememberWalkDetectEnabler(app: AppController, after: () -> Unit = {}): () -> Unit {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val launcher = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions()) {
        app.walkDetectPermissionAnswered()
        after()
    }
    return { launcher.launch(walkDetectPermissions()) }
}

@Composable
fun WalkDetectCard(app: AppController) {
    val enable = rememberWalkDetectEnabler(app)
    SportCard {
        Eyebrow("Auto-detect walks")
        val ctx = androidx.compose.ui.platform.LocalContext.current
        val allowed = com.fitcompanion.poc.data.WalkDetector.hasPermission(ctx)
        Text(when { !app.walkDetect -> "Off"; !allowed -> "On, but needs permission"; else -> "On: I'll ask when you're out walking" },
            style = MaterialTheme.typography.titleLarge)
        Text("When the phone notices you've been walking or running for about a minute, you get a notification: Track or Not now. " +
            "Track starts a GPS workout from when you set off, including the steps you'd already taken. Uses the phone's motion sensors, " +
            "not GPS, until you say Track; nothing leaves the phone. After Not now it stays quiet for 45 minutes.",
            style = MaterialTheme.typography.bodyMedium, color = Palette.TextDim)
        if (app.walkDetect && !allowed) VoltButton("Allow", onClick = enable)
        if (app.walkDetect) GhostButton("Turn off", onClick = { app.turnWalkDetect(false) })
        else VoltButton("Turn on", onClick = { app.turnWalkDetect(true); enable() })
    }
}

/** One-time offer on the Today screen. */
@Composable
fun WalkDetectOffer(app: AppController) {
    val enable = rememberWalkDetectEnabler(app) { app.markWalkDetectOffered() }
    SportCard {
        Eyebrow("Walk detection")
        Text("Needs one permission", style = MaterialTheme.typography.titleLarge)
        Text("Walk detection is on, but Android needs your OK to notice walking and count steps. Then you'll get a Track / Not now notification after about a minute of walking.",
            style = MaterialTheme.typography.bodyMedium, color = Palette.TextDim)
        androidx.compose.foundation.layout.Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            VoltButton("Allow", onClick = enable)
            GhostButton("Turn off", onClick = { app.turnWalkDetect(false); app.markWalkDetectOffered() })
        }
    }
}

/** Asks for walk-detection permission once, automatically, the first time the app opens with it on. */
@Composable
fun WalkDetectAutoAsk(app: AppController) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val wd = com.fitcompanion.poc.data.WalkDetector
    val enable = rememberWalkDetectEnabler(app)
    androidx.compose.runtime.LaunchedEffect(Unit) {
        if (wd.enabled(ctx) && !wd.asked(ctx)) {
            if (wd.hasPermission(ctx)) app.walkDetectPermissionAnswered() else enable()
        }
    }
}


/** Which day weekly totals start on (Sunday by default). */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun WeekStartCard(app: AppController) {
    SportCard {
        Eyebrow("Week starts on")
        Text(app.weekStartsOn.getDisplayName(java.time.format.TextStyle.FULL, java.util.Locale.getDefault()), style = MaterialTheme.typography.titleLarge)
        Text("Used for \"this week\" totals and weekly bars in challenges and on the Today screen.",
            style = MaterialTheme.typography.bodyMedium, color = Palette.TextDim)
        val order = listOf(java.time.DayOfWeek.SUNDAY, java.time.DayOfWeek.MONDAY, java.time.DayOfWeek.TUESDAY, java.time.DayOfWeek.WEDNESDAY,
            java.time.DayOfWeek.THURSDAY, java.time.DayOfWeek.FRIDAY, java.time.DayOfWeek.SATURDAY)
        androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            order.forEach { d ->
                com.fitcompanion.poc.ui.theme.ChoiceChip(d.getDisplayName(java.time.format.TextStyle.SHORT, java.util.Locale.getDefault()),
                    app.weekStartsOn == d, onClick = { app.changeWeekStart(d) })
            }
        }
    }
}
