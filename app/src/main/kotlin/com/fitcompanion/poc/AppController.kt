package com.fitcompanion.poc

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.fitcompanion.core.ActivityRecord
import com.fitcompanion.core.AnalysisFacts
import com.fitcompanion.core.ChallengeDefinition
import com.fitcompanion.core.ChallengeEngine
import com.fitcompanion.core.ChallengeMetric
import com.fitcompanion.core.ChallengeProgress
import com.fitcompanion.core.ChallengeValidator
import com.fitcompanion.core.DailyMetric
import com.fitcompanion.core.Everest
import com.fitcompanion.core.JourneyRoute
import com.fitcompanion.core.ValidationResult
import com.fitcompanion.core.WaypointCheck
import com.fitcompanion.poc.ai.OpenRouterClient
import com.fitcompanion.poc.ai.PlaceChecker
import com.fitcompanion.poc.ai.PathRouter
import com.fitcompanion.core.RouteSanity
import com.fitcompanion.poc.ai.Prompts
import com.fitcompanion.poc.data.ActivityRepository
import com.fitcompanion.poc.data.ChallengeStore
import com.fitcompanion.poc.data.DemoData
import com.fitcompanion.poc.data.SecretStore
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.UUID

/** Screen state for the Challenges and AI tabs. Plain Compose state; no background work. */
class AppController private constructor(context: Context) {

    private val appContext = context.applicationContext
    private val repo = ActivityRepository(appContext)
    private val store = ChallengeStore(appContext)
    private val secrets = SecretStore(appContext)
    private val places = PlaceChecker(appContext)
    val photos = com.fitcompanion.poc.data.PhotoStore(appContext)
    private val prefs = appContext.getSharedPreferences("settings", Context.MODE_PRIVATE)
    /** The phone's current time zone, read fresh each time (so travelling across zones updates "today"). */
    val zone: ZoneId get() = ZoneId.systemDefault()

    // ---- Data -------------------------------------------------------------------------------
    var useDemoData by mutableStateOf(false); private set
    var activities by mutableStateOf<List<ActivityRecord>>(emptyList()); private set
    var daily by mutableStateOf<List<DailyMetric>>(emptyList()); private set
    var lastSynced by mutableStateOf<LocalDateTime?>(null); private set
    var message by mutableStateOf<String?>(null)
    var busy by mutableStateOf(false); private set

    var challenges by mutableStateOf(store.load()); private set

    fun progressOf(c: ChallengeDefinition): ChallengeProgress =
        ChallengeEngine.progress(c, activities, LocalDate.now(zone), zone, weekStartsOn, daily)

    suspend fun refresh() = work("Syncing…") {
        if (useDemoData) {
            activities = DemoData.activities(zone = zone); daily = DemoData.daily(zone = zone)
            lastSynced = LocalDateTime.now(zone); return@work
        }
        val hcOk = repo.available()
        if (!hcOk && !cloudEnabled) error("Health Connect isn't available. Open Setup to connect Google Health instead.")
        val earliest = (challenges.filter { it.completion == null }.map { it.startDate } + LocalDate.now(zone).minusDays(90)).min()

        var hcActs = emptyList<ActivityRecord>(); var hcDaily = emptyList<DailyMetric>()
        if (hcOk) {
            hcActs = repo.activitiesSince(earliest, zone)
            hcDaily = repo.dailyMetrics(90, zone)
            freshness = repo.freshness()
        }

        var cloudActs = emptyList<ActivityRecord>(); var cloudDaily = emptyList<DailyMetric>()
        if (cloudEnabled) {
            val token = googleTokenProvider?.invoke(false)
            if (token == null) {
                cloudStatus = CloudStatus(needsSignIn = true)
            } else {
                val days = java.time.temporal.ChronoUnit.DAYS.between(earliest, LocalDate.now(zone)) + 1
                val r = com.fitcompanion.poc.data.GoogleHealthCloud(token).read(days, zone)
                cloudActs = r.activities; cloudDaily = r.daily
                cloudStatus = CloudStatus(
                    lastRead = LocalDateTime.now(zone),
                    workouts = r.activities.size,
                    newestWorkout = r.activities.maxByOrNull { it.start }?.start?.atZone(zone),
                    problems = r.problems,
                    needsSignIn = r.problems.any { it.contains("sign-in expired") },
                )
            }
        }

        activities = withRouteClimb(mergeActivities(cloudActs, hcActs))
        fetchRecentRoutes()
        daily = mergeDaily(cloudDaily, hcDaily)
        latestHr = repo.latestHeartRate()
        recordCompletions()
        lastSynced = LocalDateTime.now(zone)
        if (activities.isEmpty() && message == "Syncing…") message = "No runs or walks found yet."
    }

    // ---- Google Health cloud -------------------------------------------------------------------------
    /** Supplied by MainActivity: returns a fresh access token, showing Google's sign-in only if interactive. */
    var googleTokenProvider: (suspend (interactive: Boolean) -> String?)? = null

    var cloudEnabled by mutableStateOf(prefs.getBoolean("cloud_enabled", false)); private set

    data class CloudStatus(
        val lastRead: LocalDateTime? = null,
        val workouts: Int = 0,
        val newestWorkout: java.time.ZonedDateTime? = null,
        val problems: List<String> = emptyList(),
        val needsSignIn: Boolean = false,
    )
    var cloudStatus by mutableStateOf<CloudStatus?>(null); private set

    suspend fun connectCloud() {
        val token = try { googleTokenProvider?.invoke(true) } catch (e: Exception) { message = "Google sign-in failed: ${e.message}"; null }
        if (token == null) { if (message.isNullOrBlank()) message = "Google sign-in didn't complete. Check the setup steps, then try again."; return }
        cloudEnabled = true; prefs.edit().putBoolean("cloud_enabled", true).apply()
        refresh()
    }

    suspend fun signInCloudAgain() = connectCloud()

    fun disconnectCloud() {
        cloudEnabled = false; cloudStatus = null
        prefs.edit().putBoolean("cloud_enabled", false).apply()
    }

    /** Google Health cloud is the source of truth for Fitbit workouts; Health Connect fills gaps. */
    private fun mergeActivities(cloud: List<ActivityRecord>, hc: List<ActivityRecord>): List<ActivityRecord> {
        fun overlaps(a: ActivityRecord, b: ActivityRecord): Boolean {
            val start = maxOf(a.start, b.start); val end = minOf(a.end, b.end)
            if (!end.isAfter(start)) return false
            val overlap = java.time.Duration.between(start, end).seconds
            val shorter = minOf(java.time.Duration.between(a.start, a.end).seconds, java.time.Duration.between(b.start, b.end).seconds).coerceAtLeast(1)
            return overlap * 2 >= shorter
        }
        return (cloud + hc.filter { h -> cloud.none { overlaps(it, h) } }).sortedByDescending { it.start }
    }

    private fun mergeDaily(cloud: List<DailyMetric>, hc: List<DailyMetric>): List<DailyMetric> {
        if (cloud.isEmpty()) return hc
        val c = cloud.associateBy { it.date }; val h = hc.associateBy { it.date }
        return (c.keys + h.keys).sorted().map { d ->
            val a = c[d]; val b = h[d]
            DailyMetric(d, a?.steps ?: b?.steps, a?.restingHeartRate ?: b?.restingHeartRate, a?.hrvMillis ?: b?.hrvMillis, a?.sleepMinutes ?: b?.sleepMinutes,
                b?.distanceMeters ?: a?.distanceMeters)
        }
    }

    // ---- Sync status ------------------------------------------------------------------------------
    var freshness by mutableStateOf<List<ActivityRepository.Freshness>>(emptyList()); private set

    enum class Health { UP_TO_DATE, BEHIND, NO_DATA, NO_PERMISSION }

    data class TypeStatus(val label: String, val health: Health, val newest: java.time.ZonedDateTime?, val source: String?, val daysBehind: Long?, val sourcePackage: String? = null)

    /** Up to date = newest record is from today or yesterday (data only arrives after you sync your tracker). */
    val typeStatuses: List<TypeStatus> get() = freshness.map { f ->
        val newest = f.newest?.atZone(zone)
        val days = newest?.let { java.time.temporal.ChronoUnit.DAYS.between(it.toLocalDate(), LocalDate.now(zone)) }
        val h = when {
            !f.permitted -> Health.NO_PERMISSION
            newest == null -> Health.NO_DATA
            days != null && days <= 1 -> Health.UP_TO_DATE
            // Google Health doesn't share some types (e.g. climb) with Health Connect. Old data from
            // another app (like OHealth) isn't a problem to fix, so don't raise a warning for it.
            googleHealthSharing && f.sourcePackage != GOOGLE_HEALTH_PKG -> Health.NO_DATA
            else -> Health.BEHIND
        }
        TypeStatus(f.label, h, newest, f.sourcePackage?.let(::appName), days, f.sourcePackage)
    }

    /** One plain-English line for the top of Today. */
    val syncHeadline: Pair<Health, String> get() {
        val st = typeStatuses
        if (useDemoData) return Health.UP_TO_DATE to "Showing demo data"
        if (lastSynced == null) return Health.NO_DATA to "Not checked yet — tap sync"
        if (cloudEnabled) {
            val c = cloudStatus
            when {
                c == null || c.needsSignIn -> return Health.NO_PERMISSION to "Sign in to Google Health again (Setup)"
                c.problems.isNotEmpty() -> return Health.BEHIND to "Google Health: ${c.problems.size} type${if (c.problems.size == 1) "" else "s"} couldn't be read (Setup)"
                else -> return Health.UP_TO_DATE to "Up to date from your Google Health account"
            }
        }
        if (st.isEmpty()) return Health.NO_DATA to "Couldn't read Health Connect"
        val behind = st.filter { it.health == Health.BEHIND }
        val missing = st.filter { it.health == Health.NO_PERMISSION }
        return when {
            behind.isEmpty() && missing.isEmpty() -> Health.UP_TO_DATE to "All up to date"
            behind.isNotEmpty() -> {
                val oldest = behind.minByOrNull { it.newest!! }!!
                val who = behind.mapNotNull { it.source }.distinct().joinToString(" / ").ifEmpty { "The source app" }
                Health.BEHIND to "${behind.joinToString { it.label.substringBefore(" (") }} stop at ${oldest.newest!!.format(java.time.format.DateTimeFormatter.ofPattern("EEE d MMM"))} — $who hasn't shared newer data"
            }
            else -> Health.NO_PERMISSION to "${missing.size} data type${if (missing.size == 1) "" else "s"} not allowed — tap Setup"
        }
    }

    /** Package that wrote the most data, e.g. Google Health — used for the "open it to sync" button. */
    val mainSourcePackage: String? get() = freshness.filter { it.label != "Steps" }.mapNotNull { it.sourcePackage }
        .groupingBy { it }.eachCount().maxByOrNull { it.value }?.key ?: freshness.firstNotNullOfOrNull { it.sourcePackage }

    fun appName(pkg: String): String = when {
        pkg == GOOGLE_HEALTH_PKG -> "Google Health"
        pkg == "com.google.android.apps.fitness" -> "Google Fit"
        pkg.startsWith("com.heytap.health") -> "OHealth"
        pkg == "com.google.android.apps.healthdata" || pkg == "android" || pkg.startsWith("com.android.healthconnect.phone") -> "This phone's step counter"
        else -> runCatching {
            val pm = appContext.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        }.getOrDefault(pkg)
    }

    /** True if any data type currently comes from Google Health (the Fitbit Air's app). */
    val googleHealthSharing: Boolean get() = freshness.any { it.sourcePackage == GOOGLE_HEALTH_PKG }

    /** Opens Google Health so you can switch on its Health Connect sharing. */
    fun openSourceApp(): Boolean {
        val pkg = GOOGLE_HEALTH_PKG
        val intent = appContext.packageManager.getLaunchIntentForPackage(pkg) ?: return false
        appContext.startActivity(intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        return true
    }

    fun openHealthConnectSettings() {
        runCatching {
            appContext.startActivity(android.content.Intent(androidx.health.connect.client.HealthConnectClient.ACTION_HEALTH_CONNECT_SETTINGS)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    suspend fun setDemo(on: Boolean) { useDemoData = on; refresh() }

    // ---- Challenges ---------------------------------------------------------------------------
    fun addEverest(runs: Boolean, walks: Boolean) {
        save(Everest.definition(UUID.randomUUID().toString(), weekStartOf(LocalDate.now(zone)), runs, walks))
    }

    // ---- Built-in walks and trail photos ----------------------------------------------------------
    val walkPresets = com.fitcompanion.poc.data.WalkPresets(appContext)
    val presets: List<com.fitcompanion.poc.data.WalkPresets.Preset> by lazy { walkPresets.all() }
    fun addPreset(p: com.fitcompanion.poc.data.WalkPresets.Preset, runs: Boolean, walks: Boolean) =
        save(walkPresets.toChallenge(p, runs, walks, LocalDate.now(zone)))

    val trailPhotos = com.fitcompanion.poc.data.TrailPhotos(appContext)
    var hasMapsKey by mutableStateOf(secrets.has(MAPS_KEY)); private set
    var mapsKeyMessage by mutableStateOf<String?>(null); private set
    suspend fun saveMapsKey(key: String) {
        val k = key.trim(); if (k.isBlank()) return
        mapsKeyMessage = "Testing the key…"
        val problem = trailPhotos.testGoogleKey(k)
        if (problem == null) { secrets.put(MAPS_KEY, k); hasMapsKey = true; mapsKeyMessage = "Key works. Street View photos are on." }
        else mapsKeyMessage = "Not saved: $problem"
    }
    fun removeMapsKey() { secrets.remove(MAPS_KEY); hasMapsKey = false; mapsKeyMessage = "Key removed from this phone." }
    suspend fun photoAt(lat: Double, lon: Double, streetViewFirst: Boolean = false, placeName: String? = null, index: Int = 0) = runCatching {
        trailPhotos.near(lat, lon, secrets.get(MAPS_KEY),
            if (streetViewFirst) com.fitcompanion.poc.data.TrailPhotos.Source.STREET_VIEW else com.fitcompanion.poc.data.TrailPhotos.Source.WIKIMEDIA,
            placeName, index)
    }.getOrNull()

    fun save(c: ChallengeDefinition) { store.upsert(c); challenges = store.load() }
    fun delete(id: String) { store.delete(id); challenges = store.load() }
    /** Which challenge's own screen is open on the Challenges tab (set when tapping a challenge tile on Today). */
    var openChallengeId by mutableStateOf<String?>(null)
    fun pause(c: ChallengeDefinition) = save(c.pause(java.time.Instant.now()))
    fun resume(c: ChallengeDefinition) = save(c.resume(java.time.Instant.now()))
    /** Restart from right now: earlier activities (including earlier today) stop counting. */
    fun resetStart(c: ChallengeDefinition) = save(c.copy(startDate = LocalDate.now(zone), startedAt = java.time.Instant.now(), pauses = emptyList(), completion = null))

    /** Finished challenges, newest first: your accomplishments. */
    val completedChallenges get() = challenges.filter { it.completion != null }.sortedByDescending { it.completion!!.on }
    val activeChallenges get() = challenges.filter { it.completion == null }

    /**
     * Records each newly finished challenge once (never from demo data), so it stays in your accomplishments
     * for good. Runs after every sync.
     */
    fun recordCompletions() {
        if (useDemoData) return
        challenges.filter { it.completion == null }.forEach { c ->
            val p = progressOf(c)
            val on = p.completedOn
            if (on != null && !p.includesDemoData) store.upsert(c.copy(completion = com.fitcompanion.core.Completion(on, p.totalMeters, p.activitiesCounted)))
        }
        challenges = store.load()
    }

    /** Every step (all-day distance) or recorded workouts only, for a distance journey. */
    fun setCountAllDay(c: ChallengeDefinition, allDay: Boolean) = save(c.copy(countAllDay = allDay))

    /** Start a finished challenge again as a new one; the finished one stays in your accomplishments. */
    fun doAgain(c: ChallengeDefinition) {
        val copy = c.copy(id = UUID.randomUUID().toString(), startDate = LocalDate.now(zone), startedAt = java.time.Instant.now(),
            pauses = emptyList(), completion = null)
        save(copy)
        openChallengeId = copy.id
    }

    /** In-progress AI challenge, shown for review before saving. */
    data class ChallengeProposal(
        val prompt: String,
        val definition: ChallengeDefinition?,
        val warnings: List<String>,
        val errors: List<String>,
        val checks: List<WaypointCheck> = emptyList(),
        val checked: Boolean = false,
        /** Country the AI says the route is in (ISO code, e.g. "au"), used to look places up in the right country. */
        val countryCode: String? = null,
        /** Problems that make the route wrong (a stop in the wrong country, etc.). Blocking ones stop it being saved. */
        val problems: List<com.fitcompanion.core.RouteProblem> = emptyList(),
        /** What happened when following real paths, in plain words. */
        val pathNotes: List<String> = emptyList(),
        /** The AI's own distance estimate, for the sanity check. */
        val aiEstimateMeters: Double? = null,
    )
    var proposal by mutableStateOf<ChallengeProposal?>(null)
    var placeProgress by mutableStateOf<String?>(null); private set

    /** Sends ONLY the user's own description (and the phone's country setting) to OpenRouter. No health data. */
    suspend fun designChallenge(description: String) {
        work("Asking the AI to design your challenge…") {
            val client = aiClient() ?: error("Sign in with OpenRouter in the Coach tab first.")
            val country = java.util.Locale.getDefault().country.ifBlank { "AU" }
            val context = OpenRouterClient.Message("system",
                "The user's phone is set to country $country. If a place name is ambiguous (Torquay, Perth, Richmond…), " +
                    "use the one in that country unless they clearly mean somewhere else. Every waypoint must be in the same region as the route.")
            var reply = client.chat(listOf(
                OpenRouterClient.Message("system", Prompts.CHALLENGE_SYSTEM), context,
                OpenRouterClient.Message("user", description),
            ), temperature = 0.4, maxTokens = 3000)
            var json = Prompts.extractJson(reply.text)
            var result = ChallengeValidator.validate(Prompts.toDraft(json), UUID.randomUUID().toString(), LocalDate.now(zone))
            val firstProblems = (result as? ValidationResult.Ok)?.definition?.route?.let { RouteSanity.check(it, json.optDouble("goal_meters").takeIf { g -> !g.isNaN() }) }.orEmpty()
            if (result is ValidationResult.Invalid || firstProblems.any { it.blocksSaving }) {
                // One retry, telling the model exactly what was wrong.
                val why = (result as? ValidationResult.Invalid)?.errors.orEmpty() + firstProblems.map { it.message }
                reply = client.chat(listOf(
                    OpenRouterClient.Message("system", Prompts.CHALLENGE_SYSTEM), context,
                    OpenRouterClient.Message("user", description),
                    OpenRouterClient.Message("assistant", reply.text),
                    OpenRouterClient.Message("user", "That had problems: ${why.joinToString("; ")}. Return the corrected JSON only."),
                ), temperature = 0.2, maxTokens = 3000)
                json = Prompts.extractJson(reply.text)
                result = ChallengeValidator.validate(Prompts.toDraft(json), UUID.randomUUID().toString(), LocalDate.now(zone))
            }
            val estimate = json.optDouble("goal_meters").takeIf { !it.isNaN() && it > 0 }
            val cc = json.optString("country_code").trim().lowercase().takeIf { it.length == 2 } ?: country.lowercase()
            proposal = when (result) {
                is ValidationResult.Ok -> ChallengeProposal(description, result.definition, result.warnings, emptyList(),
                    countryCode = cc, aiEstimateMeters = estimate,
                    problems = RouteSanity.check(result.definition.route, estimate))
                is ValidationResult.Invalid -> ChallengeProposal(description, null, emptyList(), result.errors)
            }
        }
        // Journeys are checked straight away: the AI's coordinates are never trusted on their own.
        if (proposal?.definition?.let { it.metric == ChallengeMetric.DISTANCE && it.route.size >= 2 } == true) checkPlaces()
    }

    /**
     * Checks each stop on OpenStreetMap (place names only, searched in the route's country and area), then follows
     * real walking paths between them and re-measures. Finally checks the whole route still makes sense.
     */
    suspend fun checkPlaces() = work("Checking the route on OpenStreetMap…") {
        val p = proposal ?: return@work
        val def = p.definition ?: return@work
        // Re-check from the AI's named stops (not a previously routed path).
        val stops = def.route.filter { it.name.isNotBlank() }.ifEmpty { def.route }
        val area = PlaceChecker.areaOf(stops.map { it.latitude to it.longitude })
        val checks = stops.mapIndexed { i, w ->
            placeProgress = "Checking place ${i + 1} of ${stops.size}: ${w.name}"
            places.check(w.name, w.latitude, w.longitude, p.countryCode, area)
        }
        val resolved = checks.map { it.resolved() }
        val notes = mutableListOf<String>()
        val problems = RouteSanity.check(resolved, p.aiEstimateMeters)
        val path = if (problems.none { it.blocksSaving }) {
            runCatching { PathRouter.route(resolved) { placeProgress = it } }.getOrNull()
        } else null
        placeProgress = null
        val finalRoute = path?.points ?: resolved
        when {
            path == null && problems.any { it.blocksSaving } -> notes += "Paths not followed until the route is fixed."
            path == null -> notes += "Couldn't reach the walking-route service, so distance is measured in straight lines between stops. Tap Check again later."
            path.routedLegs == 0 -> notes += "No walking paths found between these stops; distance is measured in straight lines."
            else -> {
                notes += "Follows real walking paths and roads on OpenStreetMap (${path.routedLegs} of ${resolved.size - 1} legs)."
                if (path.straightLegs.isNotEmpty()) notes += "Straight line (no path found): " + path.straightLegs.joinToString(", ")
                path.detours.forEach { notes += "Long way round: $it" }
            }
        }
        val route = JourneyRoute(finalRoute)
        val updated = def.copy(route = finalRoute, goalMeters = route.totalMeters,
            milestones = route.waypointMilestones() + def.milestones.filter { m -> def.route.none { it.name == m.name } && m.atMeters <= route.totalMeters })
        proposal = p.copy(definition = updated, checks = checks, checked = true, problems = problems, pathNotes = notes)
    }

    fun acceptProposal() { if (proposal?.problems?.any { it.blocksSaving } == true) return; proposal?.definition?.let { save(it.copy(milestones = it.milestones.sortedBy { m -> m.atMeters })) }; proposal = null }

    // ---- AI analysis ---------------------------------------------------------------------------
    var model by mutableStateOf((prefs.getString("model", DEFAULT_MODEL) ?: DEFAULT_MODEL)
        .let { if (OpenRouterClient.usableForChat(it)) it else DEFAULT_MODEL }); private set
    var hasKey by mutableStateOf(secrets.has(KEY_NAME)); private set
    var answer by mutableStateOf<String?>(null); private set

    fun saveAiSettings(key: String?, newModel: String) {
        if (!key.isNullOrBlank()) secrets.put(KEY_NAME, key.trim())
        model = newModel.trim().ifBlank { DEFAULT_MODEL }
        prefs.edit().putString("model", model).apply()
        hasKey = secrets.has(KEY_NAME)
    }

    fun removeKey() { secrets.remove(KEY_NAME); hasKey = false; signInMessage = null }

    // "Sign in with OpenRouter": each person connects their own OpenRouter account (and pays their own usage).
    var signingIn by mutableStateOf(false); private set
    var signInMessage by mutableStateOf<String?>(null); private set
    private val signInScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main)
    private var signInJob: kotlinx.coroutines.Job? = null

    fun signInWithOpenRouter(openBrowser: (android.net.Uri) -> Unit) {
        signInJob?.cancel()
        signingIn = true; signInMessage = "Finish signing in on the OpenRouter page, then come back here."
        signInJob = signInScope.launch {
            try {
                val key = com.fitcompanion.poc.data.OpenRouterSignIn().signIn(openBrowser,
                    onApproved = { signInMessage = "Approved! Finishing sign-in…" },
                    awaitForeground = { inForeground.first { it } })
                secrets.put(KEY_NAME, key); hasKey = true
                signInMessage = "Signed in to OpenRouter. The coach is ready."
            } catch (e: kotlinx.coroutines.CancellationException) {
                signInMessage = null; throw e
            } catch (e: Exception) {
                signInMessage = if (e is kotlinx.coroutines.TimeoutCancellationException) "Sign-in timed out. Try again." else (e.message ?: "Sign-in failed. Try again.")
            } finally { signingIn = false }
        }
    }
    /** True while the app is on screen (set by MainActivity). */
    val inForeground = kotlinx.coroutines.flow.MutableStateFlow(true)
    fun cancelSignIn() { signInJob?.cancel(); signingIn = false; signInMessage = null }

    /** The exact text that would be sent with a question. Shown to the user first. */
    fun factsSheet(): String = AnalysisFacts.build(
        activities, daily, challenges.map { it to progressOf(it) }, LocalDate.now(zone), zone, weekStartsOn,
    )

    // ---- Coach chat ---------------------------------------------------------------------------------
    data class ChatTurn(
        val fromUser: Boolean, val text: String, val followUps: List<String> = emptyList(), val model: String? = null,
        val costUsd: Double? = null, val tokensIn: Int = 0, val tokensOut: Int = 0,
        val sources: List<String> = emptyList(),   // "Title|url" of research notes the coach had to hand
        val cutShort: Boolean = false,
        /** A trip the coach planned for this answer (opens the route screen). */
        val tripId: String? = null,
    )
    data class Conversation(val id: String, val startedAt: Long, val title: String, val turns: List<ChatTurn>, val facts: String)

    /** Saved chats, newest first. Stored only on this phone (files/coach_chats.json). */
    var conversations by mutableStateOf(loadConversations()); private set
    private var currentId by mutableStateOf<String?>(null)
    val chat: List<ChatTurn> get() = conversations.firstOrNull { it.id == currentId }?.turns ?: emptyList()
    val currentConversation get() = conversations.firstOrNull { it.id == currentId }

    /** The user's choice about sharing the summary: until they say "always", each question shows a preview first. */
    var alwaysShareSummary by mutableStateOf(prefs.getBoolean("ai_always_share", false)); private set
    fun setAlwaysShare(on: Boolean) { alwaysShareSummary = on; prefs.edit().putBoolean("ai_always_share", on).apply() }

    fun newChat() { if (!coachBusy) { currentId = null; coachError = null } }
    fun openConversation(id: String) { if (!coachBusy) { currentId = id; coachError = null } }
    fun deleteConversation(id: String) { conversations = conversations.filter { it.id != id }; if (currentId == id) currentId = null; saveConversations() }
    fun deleteAllConversations() { conversations = emptyList(); currentId = null; saveConversations() }

    /** Facts for this conversation: frozen when the chat starts so follow-ups talk about the same numbers. */
    fun currentChatFacts(): String = currentConversation?.facts ?: (factsSheet() + planFacts() + liveFacts() + pushupFacts() + "\nNow: " +
        java.time.ZonedDateTime.now(zone).format(java.time.format.DateTimeFormatter.ofPattern("EEEE d MMMM yyyy, h:mm a", java.util.Locale.ENGLISH)))

    /** Training-plan status for the facts sheet, calculated here. */
    private fun planFacts(): String = buildString {
        val today = LocalDate.now(zone)
        challenges.filter { it.plan != null && !it.paused }.forEach { c ->
            val plan = c.trainingPlan ?: return@forEach
            val spec = plan.spec
            val week = plan.weekOf(today)
            val prog = com.fitcompanion.core.TrainingPlans.progress(plan, activities, zone, today)
            val cur = prog.lastOrNull()
            appendLine()
            appendLine("## Training plan: ${spec.distance.label} (${spec.level.label})" + (if (spec.eventName.isNotBlank()) " for ${spec.eventName}" else "") + " on ${spec.eventDate}")
            appendLine("- ${java.time.temporal.ChronoUnit.DAYS.between(today, spec.eventDate)} days to go; plan has ${plan.weeks.size} weeks, ${plan.runsPerWeek} runs/week, peak week ${"%.0f".format(plan.peakWeekKm)} km, longest run ${"%.1f".format(plan.peakLongKm)} km")
            if (week != null) appendLine("- This is week ${week.number} (${week.phase}): planned ${week.sessions.size} runs, ${"%.1f".format(week.km)} km, long run ${"%.1f".format(week.longKm)} km")
            if (cur != null) appendLine("- Done so far this week: ${cur.runs} runs, ${"%.1f".format(cur.km)} km, longest ${"%.1f".format(cur.longestKm)} km")
            prog.dropLast(1).takeLast(3).forEach { w -> appendLine("- Week ${w.week.number}: ${w.runs}/${w.week.sessions.size} runs, ${"%.1f".format(w.km)} of ${"%.1f".format(w.week.km)} km") }
        }
    }

    private fun putTurns(id: String, turns: List<ChatTurn>) {
        conversations = conversations.map { if (it.id == id) it.copy(turns = turns) else it }
        saveConversations()
    }

    // ---- Live answering state (the coach keeps working if you leave the screen or the app) ----
    data class Step(val text: String, val done: Boolean)
    var coachBusy by mutableStateOf(false); private set
    var coachError by mutableStateOf<String?>(null)
    var steps by mutableStateOf<List<Step>>(emptyList()); private set
    var liveText by mutableStateOf(""); private set
    var liveReasoning by mutableStateOf(""); private set
    private val appScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main)
    private var answerJob: kotlinx.coroutines.Job? = null
    val research = com.fitcompanion.poc.data.ResearchLibrary(appContext)
    val fx = com.fitcompanion.poc.data.ExchangeRate(appContext)

    fun cancelAnswer() { answerJob?.cancel() }

    /** Starts answering in the background and returns straight away. */
    fun askInBackground(question: String) {
        if (coachBusy) return
        answerJob = appScope.launch { ask(question) }
    }

    /** The last question has no reply (e.g. the app was closed mid-answer): ask it again. */
    fun retryLast() {
        val id = currentId ?: return
        val turns = chat
        val last = turns.lastOrNull { it.fromUser } ?: return
        putTurns(id, turns.dropLastWhile { it.fromUser })
        askInBackground(last.text)
    }

    private fun step(text: String) { steps = steps.map { it.copy(done = true) } + Step(text, false) }

    private suspend fun ask(question: String) {
        val client = aiClient() ?: run { coachError = "Sign in with OpenRouter first."; return }
        coachBusy = true; coachError = null; liveText = ""; liveReasoning = ""; steps = emptyList()
        CoachService.start(appContext)
        CoachService.clearDone(appContext)
        val newConversation = currentId == null
        var facts = currentChatFacts()
        // Work out what the question is about, and gather only what's relevant to it.
        val topics = com.fitcompanion.core.QuestionTopic.of(question)
        // "I'm at X and want to walk to Y": plan it in code first, then the coach explains.
        var plannedTrip: TripResult? = null
        if (com.fitcompanion.core.Topic.TRIP in topics) {
            step("Working out your route: finding both places on OpenStreetMap")
            plannedTrip = runCatching { extractTrip(question)?.let { planTrip(it) } }
                .onFailure { e -> step("Couldn't plan the route: ${e.message}") }.getOrNull()
            tripStatus = null
            plannedTrip?.let { t -> step("Route planned: %.1f km, about %.0f min".format(t.estimate.meters / 1000, t.estimate.minutes)) }
        }
        // Workout deep-dive (heart rate, pace, hills): added once per chat, read fresh from Health Connect.
        if ((com.fitcompanion.core.Topic.WORKOUT in topics || com.fitcompanion.core.Topic.HEART in topics || com.fitcompanion.core.Topic.GENERAL in topics) && !facts.contains("## Workout analysis")) {
            step("Analysing your latest workouts: heart rate against pace and hills")
            val extra = runCatching { workoutFacts() }.getOrDefault("")
            if (extra.isNotBlank()) {
                facts += extra
                currentId?.let { cid -> conversations = conversations.map { if (it.id == cid) it.copy(facts = facts) else it }; saveConversations() }
            }
        }
        val id = currentId ?: java.util.UUID.randomUUID().toString().also { newId ->
            conversations = listOf(Conversation(newId, System.currentTimeMillis(), question.take(80), emptyList(), facts)) + conversations
            currentId = newId
        }
        val before = chat
        putTurns(id, before + ChatTurn(true, question))
        try {
            // Tell the user exactly what the coach is looking at.
            val runs = activities.count { it.kind == com.fitcompanion.core.ActivityKind.RUN }
            val walks = activities.count { it.kind == com.fitcompanion.core.ActivityKind.WALK }
            if (com.fitcompanion.core.Topic.PUSHUPS in topics) step("Reading your push-ups: ${pushups.size} sets, with the form checks from the camera")
            else step(if (newConversation) "Reading your data: $runs runs and $walks walks, ${daily.count { it.sleepMinutes != null }} nights of sleep, resting heart rate and HRV"
                 else "Using the same summary as earlier in this chat")
            if (challenges.isNotEmpty() && (com.fitcompanion.core.Topic.CHALLENGE in topics || com.fitcompanion.core.Topic.GENERAL in topics || com.fitcompanion.core.Topic.WORKOUT in topics))
                step("Checking your challenges: " + challenges.take(3).joinToString(", ") { c -> c.name.take(28) + " " + "%.0f%%".format(progressOf(c).percent) })
            research.refresh()
            val notes = research.relevant(question, topics)
            step("Looking at research: " + notes.joinToString("; ") { it.title })
            val modelName = currentModelInfo?.name ?: model.substringAfter('/')
            step("Sending a summary of your numbers to $modelName")

            val researchBlock = buildString {
                appendLine("RESEARCH NOTES (curated by the app; cite naturally, e.g. \"Australia's activity guidelines suggest…\"; don't invent other studies):")
                notes.forEachIndexed { i, n -> appendLine("[${i + 1}] ${n.title}: ${n.finding} How to use: ${n.use} Source: ${n.source}.") }
            }
            val history = before.takeLast(8).map { OpenRouterClient.Message(if (it.fromUser) "user" else "assistant", it.text) }
            val tripBlock = plannedTrip?.let { "\n" + it.facts } ?: ""
            val focus = "\nThis question is about: " + topics.joinToString(", ") { it.name.lowercase() } +
                ". Answer that. Bring in other data (runs, walks, challenges, sleep) only if it directly helps answer it."
            val messages = listOf(OpenRouterClient.Message("system", Prompts.ANALYSIS_SYSTEM + focus + "\n\n" + researchBlock + "\n" + facts + tripBlock)) + history +
                OpenRouterClient.Message("user", question)

            // Copy streamed text into the UI a few times a second.
            val reasoningBuf = StringBuffer(); val textBuf = StringBuffer()
            var thinkingShown = false; var writingShown = false
            val ticker = appScope.launch {
                while (true) {
                    liveReasoning = reasoningBuf.toString(); liveText = Prompts.splitFollowUps(textBuf.toString()).first
                    if (!thinkingShown && reasoningBuf.isNotEmpty()) { thinkingShown = true; step("$modelName is thinking it through") }
                    if (!writingShown && textBuf.isNotEmpty()) { writingShown = true; step("Writing your answer") }
                    kotlinx.coroutines.delay(120)
                }
            }
            val result = try {
                client.stream(messages, onReasoning = { reasoningBuf.append(it) }, onText = { textBuf.append(it) })
            } finally { ticker.cancel() }

            val (text, ups) = Prompts.splitFollowUps(result.text)
            if (text.isBlank()) error(if (result.finishReason == "length") "The model used up its answer length while thinking. Try again, or pick a different model."
                                      else "The model didn't send an answer. Try again or pick another model.")
            recordUsage(result.costUsd, result.promptTokens, result.completionTokens)
            putTurns(id, before + ChatTurn(true, question) + ChatTurn(false, text, ups, result.model ?: model,
                result.costUsd, result.promptTokens, result.completionTokens,
                notes.map { it.title + "|" + it.url }, cutShort = result.finishReason == "length", tripId = plannedTrip?.id))
            if (!inForeground.value) CoachService.notifyDone(appContext, text.replace("*", "").take(300))
        } catch (e: kotlinx.coroutines.CancellationException) {
            coachError = "Stopped."
        } catch (e: Exception) {
            coachError = e.message ?: "Something went wrong. Try again."
            if (!inForeground.value) CoachService.notifyDone(appContext, "Couldn't finish the answer: ${coachError}")
        } finally {
            coachBusy = false; steps = emptyList(); liveText = ""; liveReasoning = ""
            CoachService.stop(appContext)
        }
    }

    // What questions actually cost on this phone, to make estimates realistic.
    val spentUsd get() = prefs.getFloat("ai_spent", 0f).toDouble()
    val answersCount get() = prefs.getInt("ai_answers", 0)
    val avgTokensIn get() = if (answersCount >= 3) prefs.getLong("ai_in", 0) / answersCount else 4500L
    val avgTokensOut get() = if (answersCount >= 3) prefs.getLong("ai_out", 0) / answersCount else 700L
    private fun recordUsage(cost: Double?, tin: Int, tout: Int) {
        if (tin <= 0) return
        prefs.edit().putFloat("ai_spent", (spentUsd + (cost ?: 0.0)).toFloat()).putInt("ai_answers", answersCount + 1)
            .putLong("ai_in", prefs.getLong("ai_in", 0) + tin).putLong("ai_out", prefs.getLong("ai_out", 0) + tout).apply()
    }

    // ---- GPS routes ------------------------------------------------------------------------------
    val routes = com.fitcompanion.poc.data.RouteStore(appContext)

    val terrain = com.fitcompanion.poc.data.Terrain(appContext)
    /** null = not asked yet. Terrain lookups send only route coordinates to the Queensland Government / Open-Meteo. */
    var terrainEnabled by mutableStateOf(terrain.enabled); private set
    fun setTerrain(on: Boolean) {
        terrain.enabled = on; terrainEnabled = on
        if (on) fetchTerrain() else activities = withRouteClimb(activities)
    }

    /** Best climb we have for a route: terrain map if looked up, otherwise (only if terrain is off) rough GPS altitude. */
    fun routeClimb(id: String): Pair<Double, String>? {
        terrain.cached(id)?.ascentMeters?.let { return it to "terrain map" }
        if (terrainEnabled == true) return null                       // waiting for the terrain lookup; don't show the rough number
        return routes.cached(id)?.elevation?.ascentMeters?.let { it to "phone GPS (rough)" }
    }

    /**
     * A real measured climb: from a device with an altimeter. A reported 0 m doesn't count; a Fitbit Air or a phone
     * app without an altimeter writes 0 for hills too, and that used to wipe out the terrain-map climb.
     */
    private fun measuredClimb(a: ActivityRecord): Double? =
        a.ascentMeters?.takeIf { a.ascentQuality == com.fitcompanion.core.DataQuality.MEASURED && it > 1.0 }

    /** A route this app recorded over the same time as a watch workout (if the watch workout has no route of its own). */
    private fun overlappingAppRoute(a: ActivityRecord): String? = com.fitcompanion.poc.data.LiveHeart.summaries().firstOrNull { w ->
        val ws = w.startEpochMs; val we = ws + w.durationSec * 1000L
        w.routeId != null && ws < a.end.toEpochMilli() && we > a.start.toEpochMilli()
    }?.routeId

    /** Which route gives this workout its climb: its own, or one this app recorded at the same time. */
    private fun climbRouteId(a: ActivityRecord): String? =
        a.id.takeIf { routes.cached(it) != null } ?: overlappingAppRoute(a)

    /** Fills in climb from the terrain map along the route, unless a device with an altimeter measured it. */
    private fun withRouteClimb(list: List<ActivityRecord>): List<ActivityRecord> = list.map { a ->
        if (a.isDemo || measuredClimb(a) != null) a
        else climbRouteId(a)?.let { rid -> routeClimb(rid)?.let { a.copy(ascentMeters = it.first, ascentQuality = com.fitcompanion.core.DataQuality.ESTIMATED) }
            ?: a.copy(ascentMeters = null, ascentQuality = com.fitcompanion.core.DataQuality.MISSING) }
            ?: if (a.ascentMeters != null && a.ascentMeters!! <= 1.0) a.copy(ascentMeters = null, ascentQuality = com.fitcompanion.core.DataQuality.MISSING) else a
    }
    /** True once any workout route is saved on the phone (used to offer the terrain choice on Today). */
    var hasRoutes by mutableStateOf(false); private set
    fun routeAdded() {
        activities = withRouteClimb(activities)
        hasRoutes = hasRoutes || activities.any { routes.cached(it.id) != null }
        if (terrainEnabled == true) fetchTerrain()
    }

    var terrainBusy by mutableStateOf(false); private set
    /** Routes whose terrain lookup didn't work last time (no internet, service down); retried on each sync. */
    var terrainFailures by mutableStateOf(0); private set

    /** Plain-English reason for a workout's climb figure, for the "What's counted" list. */
    fun climbSource(a: ActivityRecord): String {
        val rid = climbRouteId(a)
        val viaApp = rid != null && rid != a.id
        return when {
            measuredClimb(a) != null -> "measured by your device's altimeter"
            rid != null && terrain.cached(rid)?.ascentMeters != null -> if (viaApp) "terrain map, along the route this app recorded" else "terrain map"
            rid == null -> "no GPS route for this walk on the phone. Walks your band picks up on its own have no route; " +
                "start walks from the app (or tap Track on the walk notification) so the hills can be counted"
            terrainEnabled == true && terrainBusy -> "checking the terrain map…"
            terrainEnabled == true -> "terrain lookup hasn't worked yet: tap Retry below"
            terrainEnabled == null -> "turn on the terrain map for climb"
            a.ascentMeters != null -> "phone GPS (rough)"
            else -> "GPS altitude too poor to estimate"
        }
    }
    /** Looks up terrain climb for saved routes that don't have it yet (recent first). */
    fun fetchTerrain() {
        if (terrainEnabled != true || terrainBusy) return
        val ids = activities.filter { !it.isDemo }.map { it.id }.filter { routes.cached(it) != null && terrain.cached(it) == null }.take(60) +
            com.fitcompanion.poc.data.LiveHeart.summaries().mapNotNull { it.routeId }.filter { terrain.cached(it) == null }
        if (ids.isEmpty()) return
        terrainBusy = true
        appScope.launch {
            var failed = 0
            try { ids.forEach { id -> routes.cached(id)?.let { r -> if (runCatching { terrain.climb(id, r) }.getOrNull()?.ascentMeters == null) failed++ } } }
            finally {
                terrainBusy = false; terrainFailures = failed; activities = withRouteClimb(activities)
            }
        }
    }

    /** Quietly picks up routes Health Connect already shares (no prompt) for recent runs and walks. */
    private fun fetchRecentRoutes() {
        val since = java.time.Instant.now().minus(java.time.Duration.ofDays(60))
        val todo = activities.filter { !it.isDemo && measuredClimb(it) == null && it.start.isAfter(since) &&
            (it.kind == com.fitcompanion.core.ActivityKind.RUN || it.kind == com.fitcompanion.core.ActivityKind.WALK) && routes.cached(it.id) == null }.take(40)
        if (todo.isEmpty()) { hasRoutes = hasRoutes || activities.any { routes.cached(it.id) != null }; fetchTerrain(); return }
        appScope.launch {
            var found = 0
            todo.forEach { a -> if (routes.fromHealthConnect(a.id) is com.fitcompanion.poc.data.RouteLookup.Found) found++ }
            if (found > 0) routeAdded() else { hasRoutes = hasRoutes || activities.any { routes.cached(it.id) != null }; fetchTerrain() }
        }
    }

    // ---- Live heart rate ---------------------------------------------------------------------------
    // Push-ups: counted on the phone, kept on the phone.
    private val pushupStore = com.fitcompanion.poc.data.PushupStore(context)
    var pushups by mutableStateOf(pushupStore.load()); private set
    var showPushups by mutableStateOf(false)
    fun addPushups(set: com.fitcompanion.core.PushupSet) { pushups = pushups + set; pushupStore.save(pushups) }
    fun deletePushups(set: com.fitcompanion.core.PushupSet) { pushups = pushups - set; pushupStore.save(pushups) }
    private fun pushupFacts(): String = com.fitcompanion.core.PushupAnalysis.facts(pushups, LocalDate.now(zone), zone)

    // ---- Walk auto-detect ----
    var walkDetect by mutableStateOf(com.fitcompanion.poc.data.WalkDetector.enabled(context)); private set
    fun turnWalkDetect(on: Boolean) { com.fitcompanion.poc.data.WalkDetector.setEnabled(appContext, on); walkDetect = on }
    /** Called after the permission answer: switches on (and says so) if allowed. */
    fun walkDetectPermissionAnswered() {
        val wd = com.fitcompanion.poc.data.WalkDetector
        wd.markAsked(appContext)
        if (wd.enabled(appContext) && wd.hasPermission(appContext)) { wd.register(appContext); wd.announceOn(appContext) }
        walkDetect = wd.enabled(appContext)
    }
    /** Today-screen offer dismissed. */
    var walkDetectOffered by mutableStateOf(context.getSharedPreferences("walk_detect", Context.MODE_PRIVATE).getBoolean("offered", false)); private set
    fun markWalkDetectOffered() { appContext.getSharedPreferences("walk_detect", Context.MODE_PRIVATE).edit().putBoolean("offered", true).apply(); walkDetectOffered = true }

    /**
     * "Track" tapped on the walk notification: start a GPS workout dated from when you started walking, and add
     * the steps you'd already taken (from on-phone step history). GPS itself can only start now.
     */
    fun startAutoTrack(startedAt: Long) {
        val live = com.fitcompanion.poc.data.LiveHeart
        com.fitcompanion.poc.data.WalkDetector.cancel(appContext)
        if (live.recording) { openLive(); return }
        val hasGps = androidx.core.content.ContextCompat.checkSelfPermission(appContext, android.Manifest.permission.ACCESS_FINE_LOCATION) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        val tappedAt = System.currentTimeMillis()
        val start = startedAt.coerceIn(tappedAt - 30 * 60_000L, tappedAt)
        live.preSteps = null
        live.startSession(hasGps, startedAt = start)
        LiveHeartService.start(appContext)
        openLive()
        appScope.launch {
            // Up to the tap only: the phone's step counter takes over from the tap, so the two never overlap.
            com.fitcompanion.poc.data.StepHistory.stepsBetween(appContext, start, tappedAt)?.let { before ->
                live.preSteps = before
            }
        }
    }

    /** Most recent heart-rate reading from the watch (via Health Connect), and when it was taken. */
    var latestHr by mutableStateOf<Pair<java.time.Instant, Int>?>(null); private set

    // ---- Trip planner: "I'm at X, I want to walk to Y" ----
    data class TripRequest(val from: String, val to: String, val toHint: String, val run: Boolean, val roundTrip: Boolean,
                           val fromAlts: List<String> = emptyList(), val toAlts: List<String> = emptyList(),
                           /** How the AI understood the places, in plain words (shown so you can check). */
                           val fromSaid: String = "", val toSaid: String = "")

    private var cachedArea: String? = null
    /** Your rough area ("Spring Hill, Brisbane…"), so misheard local names can be corrected. Only a ~10 km-rounded position is sent. */
    private suspend fun areaHint(): String? {
        cachedArea?.let { return it }
        val here = roughHere() ?: return java.util.Locale.getDefault().displayCountry.ifBlank { null }
        return com.fitcompanion.poc.data.TripPlanner.areaName(here.first, here.second).also { cachedArea = it }
    }

    private fun strings(a: org.json.JSONArray?) = (0 until (a?.length() ?: 0)).mapNotNull { a!!.optString(it).takeIf { s -> s.isNotBlank() } }

    /**
     * Turns what you typed or said into proper map searches (fixing speech mistakes like "Mount Cooper" →
     * Mount Coot-tha). Sends only those words and your rough area to your chosen AI. Without an AI, uses them as typed.
     */
    suspend fun interpretPlaces(from: String, to: String, run: Boolean, round: Boolean): TripRequest {
        val raw = TripRequest(from, to, "", run, round)
        val client = aiClient() ?: return raw
        tripStatus = "Understanding what you said…"
        val ask = org.json.JSONObject().put("from", from).put("to", to).put("area", areaHint() ?: "")
        val r = runCatching { client.chat(listOf(OpenRouterClient.Message("system", Prompts.PLACE_FIX_SYSTEM),
            OpenRouterClient.Message("user", ask.toString())), temperature = 0.0, maxTokens = 500) }.getOrNull() ?: return raw
        val j = runCatching { Prompts.extractJson(r.text) }.getOrNull() ?: return raw
        return TripRequest(if (from.isBlank()) "" else j.optString("from").ifBlank { from }, j.optString("to").ifBlank { to }, "", run, round,
            strings(j.optJSONArray("from_alternatives")) + listOfNotNull(from.takeIf { it.isNotBlank() }),
            strings(j.optJSONArray("to_alternatives")) + to,
            j.optString("from_said"), j.optString("to_said"))
    }
    data class TripResult(
        val id: String, val request: TripRequest,
        val from: com.fitcompanion.poc.data.TripPlanner.Place, val to: com.fitcompanion.poc.data.TripPlanner.Place,
        val toOptions: List<com.fitcompanion.poc.data.TripPlanner.Place>,
        val input: com.fitcompanion.core.TripInput, val estimate: com.fitcompanion.core.TripEstimate, val facts: String,
    )
    var trip by mutableStateOf<TripResult?>(null)
    var showTrip by mutableStateOf(false)
    var tripStatus by mutableStateOf<String?>(null)

    /** Rough area for place search: your phone's last known position (stays on the phone; only a ±25 km box is sent). */
    @android.annotation.SuppressLint("MissingPermission")
    private fun roughHere(): Pair<Double, Double>? = runCatching {
        if (androidx.core.content.ContextCompat.checkSelfPermission(appContext, android.Manifest.permission.ACCESS_COARSE_LOCATION) != android.content.pm.PackageManager.PERMISSION_GRANTED) return null
        val lm = appContext.getSystemService(android.location.LocationManager::class.java)
        listOf(android.location.LocationManager.GPS_PROVIDER, android.location.LocationManager.NETWORK_PROVIDER, android.location.LocationManager.PASSIVE_PROVIDER)
            .mapNotNull { runCatching { lm.getLastKnownLocation(it) }.getOrNull() }.maxByOrNull { it.time }?.let { it.latitude to it.longitude }
    }.getOrNull()

    /** Your usual flat pace from recent workouts (median of the last 60 days), else a typical pace. */
    private fun usualPace(run: Boolean): Pair<Double, String> {
        val kind = if (run) com.fitcompanion.core.ActivityKind.RUN else com.fitcompanion.core.ActivityKind.WALK
        val paces = activities.filter { !it.isDemo && it.kind == kind && (it.distanceMeters ?: 0.0) > 500 &&
            java.time.Duration.between(it.start, java.time.Instant.now()).toDays() < 60 }
            .map { java.time.Duration.between(it.start, it.end).seconds / (it.distanceMeters!! / 1000) }.filter { it in 150.0..1500.0 }.sorted()
        return if (paces.size >= 2) paces[paces.size / 2] to "median of your ${paces.size} ${if (run) "runs" else "walks"} in the last 60 days"
               else (if (run) 390.0 else 720.0) to "typical pace; not enough of your own ${if (run) "runs" else "walks"} yet"
    }

    fun looksLikeTrip(q: String): Boolean {
        val t = q.lowercase()
        return Regex("\\b(walk|run|jog|go|head|get|going|walking|running)\\b.*\\bto\\b").containsMatchIn(t) ||
            (Regex("\\b(i'm at|i am at|from)\\b").containsMatchIn(t) && Regex("\\bto\\b").containsMatchIn(t))
    }

    /** Sends only the message text to the AI, to pull out the two places. */
    suspend fun extractTrip(text: String): TripRequest? {
        val client = aiClient() ?: return null
        val area = areaHint()
        val r = client.chat(listOf(OpenRouterClient.Message("system", Prompts.TRIP_EXTRACT_SYSTEM + (area?.let { "\nThe user is around: $it." } ?: "")),
            OpenRouterClient.Message("user", text)), temperature = 0.0, maxTokens = 500)
        val j = runCatching { Prompts.extractJson(r.text) }.getOrNull() ?: return null
        if (!j.optBoolean("is_trip") || j.optString("to").isBlank()) return null
        return TripRequest(j.optString("from"), j.optString("to"), j.optString("to_hint"), j.optString("mode") == "run", j.optBoolean("round_trip"),
            strings(j.optJSONArray("from_alternatives")), strings(j.optJSONArray("to_alternatives")))
    }

    /**
     * Finds both places, routes along real paths, looks up heights and estimates the trip in code.
     * [toPick] lets you choose a different match for the destination.
     */
    suspend fun planTrip(req: TripRequest, toPick: com.fitcompanion.poc.data.TripPlanner.Place? = null,
                         fromPick: com.fitcompanion.poc.data.TripPlanner.Place? = null): TripResult {
        val tp = com.fitcompanion.poc.data.TripPlanner
        val cc = java.util.Locale.getDefault().country.ifBlank { "AU" }
        val here = roughHere()
        tripStatus = "Finding the start…"
        val from = fromPick ?: if (req.from.isBlank()) here?.let { com.fitcompanion.poc.data.TripPlanner.Place("Your location", "Your current location", it.first, it.second) }
                ?: error("Say where you're starting from (or allow location).")
            else (listOf(req.from) + req.fromAlts).distinct().firstNotNullOfOrNull { q -> tp.search(q, cc, here).firstOrNull() }
                ?: error("Couldn't find \"${req.fromSaid.ifBlank { req.from }}\" on the map. Try adding the suburb.")
        tripStatus = "Finding ${req.to}…"
        val options = if (toPick != null) trip?.toOptions ?: listOf(toPick)
            else (listOf(req.to) + req.toAlts + req.to.substringBefore(',')).distinct()
                .firstNotNullOfOrNull { q -> tp.search(q, cc, from.lat to from.lon).ifEmpty { null } } ?: emptyList()
        val to = toPick ?: options.firstOrNull() ?: error("Couldn't find \"${req.toSaid.ifBlank { req.to }}\" on the map. Try a street or suburb.")
        tripStatus = "Working out the walking route…"
        val route = tp.route(from, to) ?: error("The walking-route service didn't answer. Try again in a moment.")
        val id = "plan-%.5f,%.5f-%.5f,%.5f".format(java.util.Locale.ROOT, from.lat, from.lon, to.lat, to.lon)
        tripStatus = "Measuring the hills…"
        runCatching { terrain.climb(id, com.fitcompanion.poc.data.RouteInfo(tp.asTrack(route.points), "Planned route")) }
        val (pace, paceSource) = usualPace(req.run)
        val input = com.fitcompanion.core.TripInput(from.name.ifBlank { req.from }, to.name.ifBlank { req.to }, route.points, route.streets,
            terrain.heightProfile(id), terrain.source(id), req.run, req.roundTrip, pace, paceSource)
        val est = com.fitcompanion.core.TripEstimator.estimate(input)
        // What it would add to your active challenges.
        val lines = activeChallenges.filter { !it.paused && (if (req.run) it.includeRuns else it.includeWalks) }.mapNotNull { c ->
            val p = progressOf(c); val left = (c.goalMeters - p.totalMeters).coerceAtLeast(0.0)
            when (c.metric) {
                com.fitcompanion.core.ChallengeMetric.DISTANCE -> if (left > 0) "Would add %.2f km to your ${c.name} challenge (%.0f%% of the %.1f km left)".format(est.meters / 1000, minOf(100.0, est.meters / left * 100), left / 1000) else null
                com.fitcompanion.core.ChallengeMetric.ASCENT -> est.climbM?.takeIf { it > 0 && left > 0 }?.let { "Would add %.0f m of climb to ${c.name}".format(it) }
            }
        }
        tripStatus = null
        val result = TripResult(id, req, from, to, options, input, est, com.fitcompanion.core.TripEstimator.facts(input, est, lines))
        trip = result
        return result
    }

    /** Where today's steps come from, in plain words. */
    val stepsSourceLabel: String? get() = when (repo.stepsSource) {
        null -> null
        "com.fitbit.FitbitMobile" -> "Fitbit"
        "com.google.android.apps.fitness", "com.google.android.apps.healthdata" -> "Google Health"
        else -> if ("fitbit" in repo.stepsSource!!.lowercase()) "Fitbit" else "Google Health"
    }

    /** First day of the week for weekly totals. Sunday unless you change it in Setup. */
    var weekStartsOn by mutableStateOf(runCatching {
        java.time.DayOfWeek.valueOf(context.getSharedPreferences("prefs_week", Context.MODE_PRIVATE).getString("start", "SUNDAY")!!)
    }.getOrDefault(java.time.DayOfWeek.SUNDAY)); private set
    fun changeWeekStart(d: java.time.DayOfWeek) {
        appContext.getSharedPreferences("prefs_week", Context.MODE_PRIVATE).edit().putString("start", d.name).apply(); weekStartsOn = d
    }
    /** Start of the current week (by your week-start day). */
    fun weekStartOf(date: LocalDate): LocalDate = date.with(java.time.temporal.TemporalAdjusters.previousOrSame(weekStartsOn))

    var showLive by mutableStateOf(false)
    var liveTarget by mutableStateOf<Int?>(null)
    fun openLive(target: Int? = null) { liveTarget = target; showLive = true }

    /** 7-day average resting heart rate from the Fitbit, for heart-rate-reserve zones. */
    val restingHrForZones: Int? get() = daily.sortedByDescending { it.date }.mapNotNull { it.restingHeartRate }.take(7)
        .takeIf { it.isNotEmpty() }?.average()?.let { kotlin.math.round(it).toInt() }
    var heartProfileVersion by mutableStateOf(0); private set
    val maxHr: Int? get() { heartProfileVersion
        return prefs.getInt("hr_max", 0).takeIf { it > 0 } ?: prefs.getInt("hr_age", 0).takeIf { it > 0 }?.let { com.fitcompanion.core.HeartZones.estimatedMax(it) } }
    val maxHrIsEstimate: Boolean get() { heartProfileVersion; return prefs.getInt("hr_max", 0) <= 0 }
    fun setHeartProfile(age: Int?, max: Int?) {
        prefs.edit().apply { if (age != null) putInt("hr_age", age); if (max != null) putInt("hr_max", max) else remove("hr_max") }.apply()
        heartProfileVersion++
    }

    /**
     * Heart rate vs pace vs hills for your latest runs and walks (last 14 days, newest 3), worked out in code.
     * Uses the watch's heart-rate samples, the GPS route (Fitbit's, or this app's own if it tracked the same walk)
     * and terrain heights. Built fresh when you ask the coach.
     */
    private suspend fun workoutFacts(): String {
        val recent = activities.filter { !it.isDemo && it.kind != com.fitcompanion.core.ActivityKind.OTHER &&
            java.time.Duration.between(it.start, java.time.Instant.now()).toDays() < 14 }.sortedByDescending { it.start }.take(3)
        if (recent.isEmpty()) return ""
        val appSessions = com.fitcompanion.poc.data.LiveHeart.summaries().filter { it.routeId != null }
        val fmt = java.time.format.DateTimeFormatter.ofPattern("EEEE d MMM, h:mm a", java.util.Locale.ENGLISH)
        val parts = recent.map { a ->
            // Route: the watch's own if on the phone, else one this app recorded over the same time.
            val routeId = a.id.takeIf { routes.cached(it) != null } ?: appSessions.firstOrNull { w ->
                val ws = w.startEpochMs; val we = ws + w.durationSec * 1000L
                ws < a.end.toEpochMilli() && we > a.start.toEpochMilli()
            }?.routeId
            val route = routeId?.let { routes.cached(it) }
            val hr = repo.heartRate(a.start, a.end)
            val kind = if (a.kind == com.fitcompanion.core.ActivityKind.RUN) "Run" else "Walk"
            com.fitcompanion.core.WorkoutAnalysis.report(com.fitcompanion.core.WorkoutAnalysis.Input(
                title = "$kind on ${a.start.atZone(zone).format(fmt)}" + (a.distanceMeters?.let { ", %.2f km".format(it / 1000) } ?: ""),
                startMs = a.start.toEpochMilli(), endMs = a.end.toEpochMilli(),
                route = route?.points, heightAt = routeId?.let { terrain.heightProfile(it) }, heightSource = routeId?.let { terrain.source(it) },
                hr = hr, restingHr = restingHrForZones, maxHr = maxHr))
        }
        return "\n## Workout analysis (calculated by the app: heart rate vs pace vs hills; explain these, don't invent)\n" + parts.joinToString("\n")
    }

    private fun liveFacts(): String = buildString {
        val recent = com.fitcompanion.poc.data.LiveHeart.summaries().filter { System.currentTimeMillis() - it.startEpochMs < 28L * 86400_000 }
        if (recent.isEmpty()) return@buildString
        appendLine(); appendLine("## Workouts recorded in this app (phone GPS), last 28 days, newest first")
        appendLine("These are often the same walks your Fitbit also recorded: never add their distance or steps to the Health Connect totals or to each other.")
        recent.take(8).forEach { w ->
            val d = java.time.Instant.ofEpochMilli(w.startEpochMs).atZone(zone).toLocalDate()
            val pct = { z: Int -> if (w.durationSec > 0) w.secondsInZone.getOrElse(z) { 0 } * 100 / w.durationSec else 0 }
            appendLine("- $d: ${w.durationSec / 60} min" + (w.distanceMeters?.let { ", %.2f km by phone GPS".format(it / 1000) } ?: "") +
                (w.steps?.let { ", %,d steps by the phone".format(it) } ?: "") +
                (w.ascentMeters?.let { ", climb about %.0f m (estimate)".format(it) } ?: "") +
                (if (w.avg > 0) ", avg ${w.avg} bpm, max ${w.max}; time in zones 1-5: ${(1..5).joinToString("/") { "${pct(it)}%" }}" else ", no heart rate") +
                (w.targetZone?.let { t -> "; target zone $t for ${w.secondsInTarget / 60} min" } ?: ""))
        }
    }

    // ---- Training plans ------------------------------------------------------------------------------
    data class EventInfo(val found: Boolean, val name: String, val date: LocalDate?, val location: String,
                         val distances: List<String>, val url: String, val note: String, val costUsd: Double?)

    /** Looks an event up on the web (via OpenRouter's web search; costs about half a US cent extra). */
    suspend fun lookupEvent(query: String): EventInfo {
        val client = aiClient() ?: error("Sign in with OpenRouter (Coach tab) to look events up.")
        val today = LocalDate.now(zone)
        val r = client.stream(listOf(
            OpenRouterClient.Message("system", Prompts.EVENT_LOOKUP_SYSTEM + "\nToday is $today."),
            OpenRouterClient.Message("user", query.trim())), temperature = 0.1, maxTokens = 1500, webSearch = true)
        val j = Prompts.extractJson(r.text)
        recordUsage(r.costUsd, r.promptTokens, r.completionTokens)
        val date = j.optString("date").takeIf { it.isNotBlank() }?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
        val ds = j.optJSONArray("distances")
        return EventInfo(j.optBoolean("found") && date != null, j.optString("name"), date, j.optString("location"),
            (0 until (ds?.length() ?: 0)).map { ds!!.getString(it) }, j.optString("url"), j.optString("note"), r.costUsd)
    }

    fun addPlan(distance: com.fitcompanion.core.RaceDistance, level: com.fitcompanion.core.PlanLevel, eventDate: LocalDate,
                eventName: String, eventUrl: String) {
        val today = LocalDate.now(zone)
        val spec = com.fitcompanion.core.PlanSpec(distance, level, eventDate, eventName.trim(), eventUrl.trim(), today)
        val plan = com.fitcompanion.core.TrainingPlans.build(distance, level, eventDate, today, eventName, eventUrl)
        save(ChallengeDefinition(
            id = java.util.UUID.randomUUID().toString(),
            name = (if (eventName.isNotBlank()) eventName.trim() else distance.label) + " · ${level.label} plan",
            metric = com.fitcompanion.core.ChallengeMetric.DISTANCE,
            goalMeters = plan.totalKm * 1000,
            includeRuns = true,
            includeWalks = distance == com.fitcompanion.core.RaceDistance.FIVE_K && level == com.fitcompanion.core.PlanLevel.BEGINNER,
            startDate = today,
            description = "${plan.weeks.size}-week ${distance.label.lowercase()} plan to ${eventDate}",
            startedAt = java.time.Instant.now(),
            plan = spec,
        ))
    }

    private val chatFile get() = java.io.File(appContext.filesDir, "coach_chats.json")
    private fun saveConversations() {
        val arr = org.json.JSONArray()
        conversations.take(50).forEach { c ->
            arr.put(org.json.JSONObject().put("id", c.id).put("startedAt", c.startedAt).put("title", c.title).put("facts", c.facts)
                .put("turns", org.json.JSONArray().apply { c.turns.forEach { t ->
                    put(org.json.JSONObject().put("user", t.fromUser).put("text", t.text).put("model", t.model ?: "")
                        .put("followUps", org.json.JSONArray(t.followUps)).put("cost", t.costUsd ?: -1.0)
                        .put("in", t.tokensIn).put("out", t.tokensOut).put("sources", org.json.JSONArray(t.sources)).put("cut", t.cutShort))
                } }))
        }
        runCatching { chatFile.writeText(arr.toString()) }
    }
    private fun loadConversations(): List<Conversation> = runCatching {
        val arr = org.json.JSONArray(chatFile.readText())
        (0 until arr.length()).map { arr.getJSONObject(it) }.map { o ->
            val ts = o.getJSONArray("turns")
            Conversation(o.getString("id"), o.getLong("startedAt"), o.getString("title"), (0 until ts.length()).map { ts.getJSONObject(it) }.map { t ->
                val f = t.optJSONArray("followUps")
                val src = t.optJSONArray("sources")
                ChatTurn(t.getBoolean("user"), t.getString("text"), (0 until (f?.length() ?: 0)).map { f!!.getString(it) }, t.optString("model").ifBlank { null },
                    t.optDouble("cost", -1.0).takeIf { it >= 0 }, t.optInt("in"), t.optInt("out"),
                    (0 until (src?.length() ?: 0)).map { src!!.getString(it) }, t.optBoolean("cut"))
            }, o.optString("facts"))
        }.filter { it.turns.isNotEmpty() }
    }.getOrDefault(emptyList())

    // Model choice
    var models by mutableStateOf<List<OpenRouterClient.ModelInfo>>(emptyList()); private set
    var modelsMessage by mutableStateOf<String?>(null); private set
    suspend fun loadModels() {
        if (models.isNotEmpty()) return
        modelsMessage = "Loading models…"
        modelsMessage = try { models = OpenRouterClient.listModels(); null } catch (e: Exception) { e.message }
    }
    fun chooseModel(id: String) {
        if (!OpenRouterClient.usableForChat(id)) return
        model = id; prefs.edit().putString("model", id).apply()
        if (message?.contains("can't be used for chat") == true) message = null
    }
    val currentModelInfo get() = models.firstOrNull { it.id == model }

    // ---- App updates ------------------------------------------------------------------------------
    val updater = com.fitcompanion.poc.data.Updater(appContext)
    var update by mutableStateOf<com.fitcompanion.poc.data.Updater.Available?>(null); private set
    var updateProgress by mutableStateOf<Float?>(null); private set
    var updateMessage by mutableStateOf<String?>(null); private set

    /** Quiet check (on app open): only shows something if a newer build exists. */
    suspend fun checkForUpdate(manual: Boolean = false) {
        try {
            update = updater.check()
            updateMessage = if (update == null && manual) "You're on the latest build (${updater.currentBuild})." else null
        } catch (e: Exception) {
            if (manual) updateMessage = e.message ?: "Couldn't check for updates."
        }
    }

    /** The pop-up shows each time the app is opened while an update is waiting; the Today banner and Setup badge stay until you update. */
    private var promptDismissed by mutableStateOf(false)
    private var lastUpdateCheck = 0L
    val shouldPromptUpdate: Boolean get() = update != null && !promptDismissed
    fun markUpdatePrompted() { promptDismissed = true }

    /** Called whenever the app comes to the front: re-check (at most every 30 s) and show the pop-up again. */
    suspend fun onAppOpened() {
        com.fitcompanion.poc.data.WalkDetector.register(appContext) // Android can drop it; re-arm on every open
        walkDetect = com.fitcompanion.poc.data.WalkDetector.enabled(appContext) // may have been turned off from a notification
        inForeground.value = true
        promptDismissed = false
        val now = System.currentTimeMillis()
        if (now - lastUpdateCheck < 30_000) return
        lastUpdateCheck = now
        checkForUpdate()
    }

    suspend fun installUpdate() {
        val a = update ?: return
        if (!updater.canInstall()) {
            updateMessage = "Allow \"Install unknown apps\" for Fitness Companion, then come back and tap Update again."
            updater.openInstallPermissionSettings(); return
        }
        try {
            updateProgress = 0f; updateMessage = "Downloading build ${a.build}…"
            val file = updater.download(a) { updateProgress = it }
            updateProgress = null; updateMessage = null
            updater.install(file)
        } catch (e: Exception) {
            updateProgress = null; updateMessage = e.message ?: "Update failed. Try again."
        }
    }

    // ---- Data inspector ------------------------------------------------------------------------
    var inspection by mutableStateOf<ActivityRepository.Inspection?>(null); private set

    suspend fun inspect() = work("Inspecting Health Connect…") {
        if (!repo.available()) error("Health Connect isn't available on this phone.")
        inspection = repo.inspect(30, zone)
    }

    /** Plain-text version for pasting into a chat. No coordinates; dates, types, sources and totals only. */
    fun inspectionReport(): String {
        val i = inspection ?: return "No inspection yet."
        val f = java.time.format.DateTimeFormatter.ofPattern("EEE d MMM HH:mm")
        return buildString {
            appendLine("DATA INSPECTOR — Health Connect, last 30 days (${java.time.LocalDateTime.now(zone).format(f)})")
            appendLine("Permissions: " + i.permissions.entries.joinToString { "${it.key} ${if (it.value) "✓" else "✗"}" })
            appendLine("Steps today: ${i.stepsToday ?: "none"} from ${i.stepsTodaySources.ifEmpty { listOf("no app") }.joinToString()}")
            appendLine("Distance today from: ${i.distanceTodaySources.ifEmpty { listOf("no app") }.joinToString()}")
            appendLine("Exercise sessions: ${i.sessions.size}")
            i.sessions.forEach { s ->
                appendLine("- ${s.start.atZone(zone).format(f)} · ${java.time.Duration.between(s.start, s.end).toMinutes()} min · ${s.typeName} (code ${s.typeCode})" +
                    " · ${s.distanceMeters?.let { "%.2f km".format(it / 1000) } ?: "no distance"}" +
                    " · climb ${s.elevationMeters?.let { "%.0f m".format(it) } ?: "none"} · route ${s.hasRoute}" +
                    " · from ${s.sourceApp} · ${if (s.countedAs == com.fitcompanion.core.ActivityKind.OTHER) "NOT counted as run/walk" else "counted as ${s.countedAs.name.lowercase()}"}" +
                    (s.title?.takeIf { it.isNotBlank() }?.let { " · title '$it'" } ?: ""))
            }
        }
    }

    // ---- Photos and notes ------------------------------------------------------------------------
    /** Bumped whenever photos or notes change, so screens re-read them. */
    var journalVersion by mutableStateOf(0); private set
    fun journalChanged() { journalVersion++ }
    fun setNote(activityId: String, text: String) { photos.setNote(activityId, text); journalChanged() }

    val recentActivities: List<ActivityRecord> get() = activities.sortedByDescending { it.start }

    fun deleteAllLocalData() {
        photos.deleteAll(); journalChanged()
        store.deleteAll(); challenges = emptyList(); pushupStore.deleteAll(); pushups = emptyList(); removeKey(); removeMapsKey(); trailPhotos.clearCache()
        appContext.getSharedPreferences("geocode_cache", Context.MODE_PRIVATE).edit().clear().apply()
        activities = emptyList(); daily = emptyList(); answer = null; proposal = null
        deleteAllConversations()
        com.fitcompanion.poc.data.LiveHeart.deleteAll()
        routes.deleteAll()
        terrain.deleteAll()
    }

    private fun aiClient(): OpenRouterClient? = secrets.get(KEY_NAME)?.let { OpenRouterClient(it, model) }

    private suspend fun work(label: String, block: suspend () -> Unit) {
        busy = true; message = label
        try { block(); if (message == label) message = null }
        catch (e: Exception) { message = e.message ?: e::class.simpleName }
        finally { busy = false; placeProgress = null }
    }

    companion object {
        @Volatile private var instance: AppController? = null
        /** One controller for the whole app, so a coach answer keeps going when screens change. */
        fun get(context: Context): AppController = instance ?: synchronized(this) {
            instance ?: AppController(context.applicationContext).also { instance = it }
        }
        const val KEY_NAME = "openrouter_key"
        const val MAPS_KEY = "google_maps_key"
        /** Google Health is the renamed Fitbit app and keeps the Fitbit package name. */
        const val GOOGLE_HEALTH_PKG = "com.fitbit.FitbitMobile"
        /** A starting suggestion only; change it in AI settings to any OpenRouter model id. */
        const val DEFAULT_MODEL = "openai/gpt-5.2"
    }
}

/** Helpers shared by the screens. */
fun ChallengeDefinition.unitWord() = if (metric == ChallengeMetric.ASCENT) "climbed" else "travelled"
