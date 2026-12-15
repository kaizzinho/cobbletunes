package com.kaizzinho.cobbletunes.client.sound

import com.kaizzinho.cobbletunes.LOGGER
import com.kaizzinho.cobbletunes.MOD_ID
import com.kaizzinho.cobbletunes.client.config.CobbleTunesClientConfig
import net.minecraft.client.MinecraftClient
import net.minecraft.sound.SoundCategory

class ClientMusicPlayer(private val config: CobbleTunesClientConfig) {

    private fun debugLog(message: String) {
        if (config.debugLogging) {
            LOGGER.info("[$MOD_ID] [Debug] $message")
        }
    }

    private var currentContext: MusicContext = MusicContext.AMBIENCE
    private var currentTrackId: String? = null
    private var currentTrack: MusicTrack? = null
    private var currentSound: FadingSoundInstance? = null
    private var currentAmbienceTrack: MusicTrack? = null
    private var currentBiomeId: String? = null

    private var activeZoneContext: MusicContext? = null
    private var activeZoneTrack: MusicTrack? = null
    private var villageCooldownEndsAtMillis: Long? = null
    private var visitZoneId: String? = null
    private var visitZoneTrack: MusicTrack? = null
    private val lastVisitTrackIds = mutableMapOf<String, String>()

    private var volumeSuspended = false
    private var battleGroup = BattleMusicGroup.STANDARD
    private var evolutionDucking = false

    // keep the latest biome through battle and victory
    private var overrideBiomeId: String? = null
    private var overrideBiomeTrack: MusicTrack? = null

    private val gameCornerQueue = ArrayDeque<MusicTrack>()
    private var lastGameCornerTrackId: String? = null

    private data class BiomeTrackMemory(
        val track: MusicTrack,
        var leftAtTick: Long? = null,
        var expiryTicks: Long = 0L,
        var meaningfulTransitionsSinceExit: Int = 0
    )

    private val biomeTrackMemory: MutableMap<String, BiomeTrackMemory> = mutableMapOf()
    private val warnedMissingBiomes = mutableSetOf<String>()
    private var activeBiomeMemoryId: String? = null
    private var ambienceMemoryTick: Long = 0L
    private var ambienceSegmentStartedAtMillis: Long? = null

    private var pendingBiomeId: String? = null
    private var pendingTrack: MusicTrack? = null
    private var pendingSilenceEndsAtMillis: Long? = null

    private var debounceBiomeId: String? = null
    private var debounceEndsAtMillis: Long? = null

    private val VILLAGE_COOLDOWN_MIN_SECONDS = 5f
    private val VILLAGE_COOLDOWN_MAX_SECONDS = 60f
    private val EVOLUTION_DUCK_MULTIPLIER = 0.20f
    private val BIOME_MEMORY_MIN_TICKS = 3L * 60L * 20L
    private val BIOME_MEMORY_MAX_TICKS = 6L * 60L * 20L
    private val BIOME_MEMORY_TRANSITION_LIMIT = 3


    fun beginBattle(group: BattleMusicGroup) {
        battleGroup = group
        if (!isBattleContext(currentContext)) {
            stopCurrent(if (battleMusicVolume() <= 0f) 0f else config.crossfadeSeconds)
            currentContext = MusicContext.SILENT_BATTLE
        }
    }

    fun prepareCaptureMusic() {
        battleGroup = BattleMusicGroup.STANDARD
    }

    fun isBattleReplacementEnabled(): Boolean =
        config.replaceBattleMusic && (battleGroup != BattleMusicGroup.RCT || config.replaceRctTrainerMusic)

    fun battleMusicVolume(): Float = if (!isBattleReplacementEnabled()) 0f else
        config.musicVolume.coerceAtLeast(0f) * config.battleVolume.coerceIn(0f, 1f) * when (battleGroup) {
            BattleMusicGroup.RCT -> config.rctBattleVolume.coerceIn(0f, 1f)
            BattleMusicGroup.PVP -> config.pvpBattleVolume.coerceIn(0f, 1f)
            BattleMusicGroup.STANDARD -> 1f
        }

    fun playBattleContext(
        context: MusicContext,
        dexNumber: Int? = null,
        opposingDexNumbers: List<Int> = emptyList(),
        opposingRegionalVariants: List<String> = emptyList(),
        primaryRegionalVariant: String = "",
        legendaryForm: String = "",
        preferredRegion: RegionOfOrigin? = null,
        factionTheme: String? = null
    ) {

        // tower zones only change ambience, not trainer routing
        val routedContext = context

        val track = when (routedContext) {
            MusicContext.LEGENDARY_BATTLE -> {
                if (dexNumber == null) {
                    LOGGER.warn("[$MOD_ID] LEGENDARY_BATTLE without dex number, falling back to WILD_BATTLE pool")
                    pickFrom(TrackRegistry.tracksFor(MusicContext.WILD_BATTLE))
                } else TrackRegistry.legendaryTrackFor(
                    dexNumber,
                    legendaryForm,
                    primaryRegionalVariant
                )
            }
            MusicContext.WILD_BATTLE -> dexNumber?.let {
                TrackRegistry.wildTrackFor(it, primaryRegionalVariant)
            }
                ?: pickFrom(TrackRegistry.tracksFor(context))
            MusicContext.TRAINER_BATTLE,
            MusicContext.GYM_LEADER_BATTLE,
            MusicContext.ELITE_FOUR_BATTLE,
            MusicContext.CHAMPION_BATTLE,
            MusicContext.PVP_BATTLE,
            MusicContext.FRONTIER_BRAIN_BATTLE ->
                TrackRegistry.regionalBattleTrackFor(
                    context = routedContext,
                    dexNumbers = opposingDexNumbers,
                    preferredRegion = preferredRegion,
                    regionalVariants = opposingRegionalVariants
                ) ?: pickFrom(TrackRegistry.tracksFor(routedContext))
            MusicContext.FACTION_BATTLE -> factionTheme
                ?.let(TrackRegistry::factionBattleTrackFor)
                ?: TrackRegistry.regionalBattleTrackFor(
                    MusicContext.TRAINER_BATTLE,
                    opposingDexNumbers,
                    preferredRegion,
                    opposingRegionalVariants
                )
            MusicContext.BATTLE_TOWER_BATTLE -> TrackRegistry.battleTowerBattleTrack()
            else -> pickFrom(TrackRegistry.tracksFor(routedContext))
        } ?: run {
            LOGGER.warn("[$MOD_ID] No track for $context, leaving current music")
            return
        }

        debugLog(
            "[Battle start] Picked: ${track.id} for $routedContext" +
                (factionTheme?.let { " (factionTheme=$it)" }
                    ?: preferredRegion?.let { " (preferredRegion=$it)" }
                    ?: "")
        )
        play(routedContext, track)
    }

    fun playExactTrainerBattle(track: MusicTrack) {
        debugLog("[Special trainer] Playing exact track: ${track.id}")
        play(MusicContext.TRAINER_BATTLE, track)
    }

    fun playBossBattle(
        tierName: String,
        opposingDexNumbers: List<Int>,
        opposingRegionalVariants: List<String> = emptyList()
    ) {
        playTierWeightedBattle("Boss", tierName, opposingDexNumbers, opposingRegionalVariants)
    }

    fun playRaidBattle(
        tierName: String,
        opposingDexNumbers: List<Int>,
        opposingRegionalVariants: List<String> = emptyList()
    ) {
        playTierWeightedBattle("Raid", tierName, opposingDexNumbers, opposingRegionalVariants)
    }

    fun playAlphaBattle(
        opposingDexNumbers: List<Int>,
        opposingRegionalVariants: List<String> = emptyList()
    ) {
        playTierWeightedBattle("Alpha", "ALPHA", opposingDexNumbers, opposingRegionalVariants)
    }

    private fun playTierWeightedBattle(
        label: String,
        tierName: String,
        opposingDexNumbers: List<Int>,
        opposingRegionalVariants: List<String>
    ) {

        val pick = TrackRegistry.bossTrackFor(
            opposingDexNumbers,
            tierName,
            opposingRegionalVariants
        ) ?: run {
            LOGGER.warn("[$MOD_ID] No regional $label track available, leaving current music")
            return
        }

        debugLog(
            "[$label battle] tier=${tierName.uppercase()} region=${pick.region?.name ?: "UNKNOWN"} " +
                "source=${pick.source} track=${pick.track.id}"
        )
        play(pick.context, pick.track)
    }

    fun playVictoryTheme(track: MusicTrack) {
        if (!isBattleReplacementEnabled()) return
        debugLog("[Victory] Playing immediately: ${track.id}")
        play(
            context = MusicContext.VICTORY,
            track = track,
            force = true,
            fadeInSeconds = 0.20f,
            fadeOutSeconds = 0.25f
        )
    }

    fun finishVictoryTheme() {
        if (currentContext != MusicContext.VICTORY) return
        debugLog("[Victory] Ending; resuming latest world music")
        playAmbience()
    }


    fun playAmbience() {
        if (isWorldOverrideContext(currentContext)) {
            stopCurrent()
            currentContext = MusicContext.AMBIENCE
        }
        if (!config.replaceAmbience) {
            stopCurrent(); currentContext = MusicContext.AMBIENCE; return
        }

        // zone wins when resuming
        val zoneContext = activeZoneContext
        val zoneTrack = activeZoneTrack
        if (zoneContext != null && zoneTrack != null) {
            overrideBiomeId = null
            overrideBiomeTrack = null
            if (zoneContext == MusicContext.VILLAGE_STRUCTURE) {
                villageCooldownEndsAtMillis = null
            }
            debugLog("[Battle end resume] Restoring active zone: ${zoneTrack.id} ($zoneContext)")
            play(zoneContext, zoneTrack, force = true)
            return
        }

        // don't resume stale ambience
        val latestOverrideTrack = overrideBiomeTrack
        if (latestOverrideTrack != null) {
            val latestOverrideBiome = overrideBiomeId
            overrideBiomeId = null
            overrideBiomeTrack = null
            pendingTrack = null
            pendingBiomeId = null
            pendingSilenceEndsAtMillis = null
            debounceBiomeId = null
            debounceEndsAtMillis = null
            latestOverrideBiome?.let(::commitBiomeMemoryVisit)
            currentBiomeId = latestOverrideBiome
            currentAmbienceTrack = latestOverrideTrack
            debugLog("[Battle end resume] Using latest observed biome: ${latestOverrideTrack.id} ($latestOverrideBiome)")
            play(MusicContext.AMBIENCE, latestOverrideTrack, force = true)
            return
        }

        // queued track wins over stale ambience
        val track = if (pendingTrack != null) {
            val t = pendingTrack!!
            debugLog("[Battle end resume] Using pending track: ${t.id}")
            pendingTrack = null
            pendingSilenceEndsAtMillis = null
            val resumedBiome = pendingBiomeId
            resumedBiome?.let(::commitBiomeMemoryVisit)
            currentBiomeId = resumedBiome
            pendingBiomeId = null
            currentAmbienceTrack = t
            t
        } else {
            currentAmbienceTrack
                ?: pickFrom(TrackRegistry.tracksFor(MusicContext.AMBIENCE))
                ?: run { LOGGER.warn("[$MOD_ID] No ambience tracks registered"); return }
        }
        currentAmbienceTrack = track
        debugLog("[Battle end resume] Playing: ${track.id}")
        play(MusicContext.AMBIENCE, track)
    }

    fun handlePlayerDeath() {
        resetZoneVisits()
        battleGroup = BattleMusicGroup.STANDARD
        debugLog(
            if (isMusicMutedNow()) "[Death] Music muted so respawn silence is skipped"
            else "[Death] Stopping battle music 30s silence before biome re-detect"
        )
        stopCurrent()
        currentContext = MusicContext.AMBIENCE

        // clear old world state on respawn
        currentBiomeId = null
        currentAmbienceTrack = null
        activeZoneContext = null
        activeZoneTrack = null
        villageCooldownEndsAtMillis = null
        resetGameCornerQueue()
        lastGameCornerTrackId = null
        overrideBiomeId = null
        overrideBiomeTrack = null
        biomeTrackMemory.clear()
        warnedMissingBiomes.clear()
        activeBiomeMemoryId = null
        debounceBiomeId = null
        debounceEndsAtMillis = null

        pendingBiomeId = null
        pendingTrack = null
        pendingSilenceEndsAtMillis = if (isMusicMutedNow()) {
            null
        } else {
            System.currentTimeMillis() + 30_000L
        }
    }

    fun beginWorldJoinSilence() {
        resetZoneVisits()
        currentContext = MusicContext.AMBIENCE
        battleGroup = BattleMusicGroup.STANDARD
        warnedMissingBiomes.clear()
        stopCurrent()
        ambienceSegmentStartedAtMillis = null
        worldJoinReadyTicks = 0

        if (isMusicMutedNow()) {
            pendingSilenceEndsAtMillis = null
            pendingBiomeId = null
            pendingTrack = null
            debounceBiomeId = null
            debounceEndsAtMillis = null
            currentBiomeId = null
            currentAmbienceTrack = null
            activeZoneContext = null
            activeZoneTrack = null
            villageCooldownEndsAtMillis = null
            resetGameCornerQueue()
            lastGameCornerTrackId = null
            overrideBiomeId = null
            overrideBiomeTrack = null
            currentContext = MusicContext.AMBIENCE
            debugLog("[World join] Music muted so startup silence is skipped")
            return
        }

        pendingSilenceEndsAtMillis = System.currentTimeMillis() +
                (config.worldJoinSilenceSeconds * 1000).toLong()
        pendingBiomeId = null; pendingTrack = null
        debounceBiomeId = null; debounceEndsAtMillis = null
        currentBiomeId = null; currentAmbienceTrack = null
        activeZoneContext = null; activeZoneTrack = null
        resetGameCornerQueue(); lastGameCornerTrackId = null
        overrideBiomeId = null; overrideBiomeTrack = null
        currentContext = MusicContext.AMBIENCE
        debugLog("[World join] Silence for ${config.worldJoinSilenceSeconds}s")
    }

    fun updateAmbienceBiome(biomeId: String) {
        if (!config.replaceAmbience) return

        if (isMusicMutedNow() && !isWorldOverrideContext(currentContext) && activeZoneContext == null) {
            val track = resolveTrackForBiome(biomeId) ?: return
            currentBiomeId = biomeId
            currentAmbienceTrack = track
            pendingSilenceEndsAtMillis = null
            pendingBiomeId = null
            pendingTrack = null
            debounceBiomeId = null
            debounceEndsAtMillis = null
            currentContext = MusicContext.AMBIENCE
            currentTrack = track
            currentTrackId = track.id
            return
        }

        // victory blocks playback, not detection
        if (isWorldOverrideContext(currentContext)) {
            val track = resolveTrackForBiome(biomeId) ?: return
            if (overrideBiomeId != biomeId || overrideBiomeTrack?.id != track.id) {
                debugLog("[Biome update during override] Remembering: ${track.id} ($biomeId)")
            }
            overrideBiomeId = biomeId
            overrideBiomeTrack = track
            return
        }

        if (currentContext != MusicContext.AMBIENCE &&
            currentContext != MusicContext.MENU) return

        resolvePendingSilenceIfElapsed()

        if (pendingSilenceEndsAtMillis != null) {
            refreshPendingTrack(biomeId)
            return
        }

        if (debounceBiomeId != null) {
            handleBiomeTransitionDebounce(biomeId)
            return
        }

        if (biomeId == currentBiomeId) {
            checkAndRotateCurrentTrack(biomeId)
            return
        }

        handleBiomeTransitionDebounce(biomeId)
    }


    private var currentSoundStartedAtMillis: Long = 0L
    private var worldJoinReadyTicks = 0
    private val WORLD_JOIN_READY_TICKS = 10

    fun enterGameCorner() {
        if (!config.replaceAmbience) return
        if (activeZoneContext == MusicContext.GAME_CORNER) return

        val track = nextGameCornerTrack() ?: run {
            LOGGER.warn("[$MOD_ID] No Game Corner tracks registered")
            return
        }
        playZoneAmbience(MusicContext.GAME_CORNER, track)
    }

    fun tick() {
        syncVolumeSuspension()
        if (volumeSuspended) return
        currentSound?.setTargetVolume(volumeFor(currentContext))

        val client = MinecraftClient.getInstance()
        if (client.world != null && !client.isPaused) {
            ambienceMemoryTick++
        }

        when (currentContext) {
            MusicContext.GAME_CORNER -> tickGameCorner()
            MusicContext.VILLAGE_STRUCTURE -> tickVillageStructure()
            else -> Unit
        }
    }

    private fun tickGameCorner() {
        if (activeZoneContext != MusicContext.GAME_CORNER) return

        val sound = currentSound ?: return
        if (System.currentTimeMillis() - currentSoundStartedAtMillis < 1_000L) return
        if (MinecraftClient.getInstance().soundManager.isPlaying(sound)) return

        val next = nextGameCornerTrack() ?: return
        activeZoneTrack = next
        debugLog("[Game corner] Track finished; next: ${next.id}")
        play(
            context = MusicContext.GAME_CORNER,
            track = next,
            force = true,
            fadeInSeconds = 0.15f,
            fadeOutSeconds = 0f
        )
    }

    private fun tickVillageStructure() {
        if (activeZoneContext != MusicContext.VILLAGE_STRUCTURE) return
        val track = activeZoneTrack ?: return
        val now = System.currentTimeMillis()

        val cooldownEnds = villageCooldownEndsAtMillis
        if (cooldownEnds != null) {
            if (now < cooldownEnds) return
            villageCooldownEndsAtMillis = null
            debugLog("[Village] Cooldown ended replaying ${track.id}")
            play(
                context = MusicContext.VILLAGE_STRUCTURE,
                track = track,
                force = true,
                fadeInSeconds = 0.15f,
                fadeOutSeconds = 0f
            )
            return
        }

        if (now - currentSoundStartedAtMillis < 1_000L) return
        val sound = currentSound
        if (sound != null && MinecraftClient.getInstance().soundManager.isPlaying(sound)) return

        stopPhysicalSound(0f)
        val seconds = randomSecondsInRange(VILLAGE_COOLDOWN_MIN_SECONDS, VILLAGE_COOLDOWN_MAX_SECONDS)
        villageCooldownEndsAtMillis = now + (seconds * 1000).toLong()
        debugLog("[Village] Track finished waiting ${seconds.toInt()}s before replay")
    }

    private fun nextGameCornerTrack(): MusicTrack? {
        val pool = TrackRegistry.tracksFor(MusicContext.GAME_CORNER)
        if (pool.isEmpty()) return null

        if (gameCornerQueue.isEmpty()) {
            val shuffled = pool.shuffled().toMutableList()
            if (shuffled.size > 1 && shuffled.first().id == lastGameCornerTrackId) {
                val swapIndex = shuffled.indexOfFirst { it.id != lastGameCornerTrackId }
                if (swapIndex > 0) {
                    val first = shuffled[0]
                    shuffled[0] = shuffled[swapIndex]
                    shuffled[swapIndex] = first
                }
            }
            gameCornerQueue.addAll(shuffled)
        }

        return gameCornerQueue.removeFirst().also { lastGameCornerTrackId = it.id }
    }

    private fun resetGameCornerQueue() {
        gameCornerQueue.clear()
    }

    fun updateZoneVisit(zoneId: String) {
        if (visitZoneId == zoneId) return
        visitZoneId = zoneId
        visitZoneTrack = null
    }

    fun resetZoneVisits() {
        visitZoneId = null
        visitZoneTrack = null
        lastVisitTrackIds.clear()
    }

    fun playVisitLoopZone(zoneId: String, candidates: List<MusicTrack>): Boolean {
        updateZoneVisit(zoneId)
        val selected = visitZoneTrack ?: run {
            val previousId = lastVisitTrackIds[zoneId]
            val pool = candidates.filter { it.id != previousId }.ifEmpty { candidates }
            val track = pool.randomOrNull()?.copy(loop = true) ?: return false
            visitZoneTrack = track
            lastVisitTrackIds[zoneId] = track.id
            track
        }
        // repeated zone packets must not restart the selected loop
        if (activeZoneContext != MusicContext.SPECIAL_STRUCTURE || activeZoneTrack?.id != selected.id) {
            playZoneAmbience(MusicContext.SPECIAL_STRUCTURE, selected)
        }
        return true
    }

    fun playZoneAmbience(context: MusicContext, track: MusicTrack) {
        if (!config.replaceAmbience) return

        if (activeZoneContext == MusicContext.GAME_CORNER && context != MusicContext.GAME_CORNER) {
            resetGameCornerQueue()
        }
        villageCooldownEndsAtMillis = null
        activeZoneContext = context
        activeZoneTrack = track
        pendingSilenceEndsAtMillis = null; pendingBiomeId = null; pendingTrack = null
        debounceBiomeId = null; debounceEndsAtMillis = null

        // keep zone updates while battle owns audio
        if (isWorldOverrideContext(currentContext)) {
            debugLog("[Zone update during override] Remembering: ${track.id} ($context)")
            return
        }

        debugLog("[Zone enter] Playing: ${track.id} ($context)")
        play(context, track)
    }

    fun playVillageAmbience(track: MusicTrack) {
        if (!config.replaceAmbience) return

        if (activeZoneContext == MusicContext.GAME_CORNER) resetGameCornerQueue()
        val oneShotTrack = track.copy(loop = false)
        activeZoneContext = MusicContext.VILLAGE_STRUCTURE
        activeZoneTrack = oneShotTrack
        villageCooldownEndsAtMillis = null
        pendingSilenceEndsAtMillis = null; pendingBiomeId = null; pendingTrack = null
        debounceBiomeId = null; debounceEndsAtMillis = null

        if (isWorldOverrideContext(currentContext)) {
            debugLog("[Village update during override] Remembering: ${oneShotTrack.id}")
            return
        }

        debugLog("[Village enter] Playing once: ${oneShotTrack.id}")
        play(MusicContext.VILLAGE_STRUCTURE, oneShotTrack)
    }

    fun clearZone(currentBiomeId: String?) {
        if (activeZoneContext == MusicContext.GAME_CORNER) resetGameCornerQueue()
        activeZoneContext = null
        activeZoneTrack = null
        villageCooldownEndsAtMillis = null
        if (!config.replaceAmbience) return

        // keep zone exits while battle owns audio
        if (isWorldOverrideContext(currentContext)) {
            debugLog("[Zone exit during override] Cleared active zone; override music continues")
            return
        }

        if (isMusicMutedNow(MusicContext.AMBIENCE)) {
            stopCurrent(0f)
            currentContext = MusicContext.AMBIENCE
            pendingSilenceEndsAtMillis = null
            pendingTrack = null
            pendingBiomeId = null
            debounceBiomeId = null
            debounceEndsAtMillis = null
            this.currentBiomeId = currentBiomeId
            this.currentAmbienceTrack = currentBiomeId?.let(::resolveTrackForBiome)
            currentTrack = currentAmbienceTrack
            currentTrackId = currentAmbienceTrack?.id
            debugLog("[Zone exit] Music muted so biome resume is armed without debounce")
            return
        }

        stopCurrent()
        currentContext = MusicContext.AMBIENCE
        this.currentBiomeId = null
        this.currentAmbienceTrack = null
        debounceBiomeId = null; debounceEndsAtMillis = null
        pendingSilenceEndsAtMillis = null; pendingTrack = null; pendingBiomeId = null
        debugLog("[Zone exit] Forcing fresh biome re-detection (was in zone, now at biome $currentBiomeId)")
        // debounce starts right after zone exit
        if (currentBiomeId != null) {
            handleBiomeTransitionDebounce(currentBiomeId)
        }
    }


    fun isMenuThemeAudible(): Boolean {
        val sound = currentSound ?: return false
        return currentContext == MusicContext.MENU &&
                MinecraftClient.getInstance().soundManager.isPlaying(sound)
    }

    fun playMenuTheme(track: MusicTrack) {
        if (!config.replaceMenuMusic) return
        if (isMenuThemeAudible() && currentTrackId == track.id) return
        debugLog("[Menu] Playing: ${track.id}")
        play(MusicContext.MENU, track, force = true)
    }

    fun stopMenuTheme() {
        if (currentContext == MusicContext.MENU) stopCurrent()
    }


    private fun checkAndRotateCurrentTrack(biomeId: String) {
        val track = biomeTrackMemory[biomeId]?.track ?: run {
            handleBiomeTransitionDebounce(biomeId)
            return
        }

        val soundAge = System.currentTimeMillis() - currentSoundStartedAtMillis
        val soundFinished = currentContext == MusicContext.AMBIENCE &&
                currentTrackId == track.id &&
                soundAge > 2000L &&
                (currentSound == null || !MinecraftClient.getInstance().soundManager.isPlaying(currentSound!!))

        if (soundFinished) {
            debugLog("[Rotation] track finished — queuing next for biome $biomeId")
            stopAmbienceAudio()
            biomeTrackMemory.remove(biomeId)

            val fresh = resolveTrackForBiome(biomeId) ?: return
            val silenceSeconds = randomSecondsInRange(
                config.trackEndSilenceMinSeconds, config.trackEndSilenceMaxSeconds
            )
            debugLog("[Silence] Track-end silence: ${silenceSeconds.toInt()}s")
            beginPendingSilence(biomeId, fresh, silenceSeconds)
        }
    }

    private fun handleBiomeTransitionDebounce(biomeId: String) {
        if (biomeId != debounceBiomeId) {
            stopAmbienceAudio()
            debounceBiomeId = biomeId
            val seconds = randomSecondsInRange(
                config.biomeTransitionSilenceMinSeconds, config.biomeTransitionSilenceMaxSeconds
            )
            debounceEndsAtMillis = System.currentTimeMillis() + (seconds * 1000).toLong()
            debugLog("[Debounce] Biome change → $biomeId, waiting ${seconds.toInt()}s")
            return
        }

        val endsAt = debounceEndsAtMillis ?: return
        if (System.currentTimeMillis() < endsAt) return

        debounceBiomeId = null; debounceEndsAtMillis = null
        val track = resolveTrackForBiome(biomeId) ?: return
        commitBiomeMemoryVisit(biomeId)
        currentBiomeId = biomeId; currentAmbienceTrack = track

        debugLog("[Debounce commit] Playing ${track.id} for biome $biomeId")
        if (currentContext == MusicContext.AMBIENCE) play(MusicContext.AMBIENCE, track)
    }

    private fun resolveTrackForBiome(biomeId: String): MusicTrack? {
        val remembered = biomeTrackMemory[biomeId]
        if (remembered != null) {
            val leftAtTick = remembered.leftAtTick
            if (leftAtTick == null) return remembered.track

            val elapsedTicks = (ambienceMemoryTick - leftAtTick).coerceAtLeast(0L)
            val expiredByTime = remembered.expiryTicks > 0L && elapsedTicks >= remembered.expiryTicks
            val expiredByTravel = remembered.meaningfulTransitionsSinceExit >= BIOME_MEMORY_TRANSITION_LIMIT

            if (!expiredByTime && !expiredByTravel) return remembered.track

            val previousTrackId = remembered.track.id
            val reason = when {
                expiredByTime && expiredByTravel -> "time and travel"
                expiredByTime -> "time"
                else -> "travel"
            }
            val fresh = selectFreshTrackForBiome(biomeId, previousTrackId) ?: return remembered.track
            biomeTrackMemory[biomeId] = BiomeTrackMemory(track = fresh)
            debugLog(
                "[Biome memory] Expired $biomeId by $reason; " +
                    "${previousTrackId} -> ${fresh.id}"
            )
            return fresh
        }

        val fresh = selectFreshTrackForBiome(biomeId, excludeTrackId = null) ?: run {
            if (warnedMissingBiomes.add(biomeId)) {
                LOGGER.warn("[$MOD_ID] No ambience track for biome: $biomeId")
            }
            return null
        }
        biomeTrackMemory[biomeId] = BiomeTrackMemory(track = fresh)
        return fresh
    }

    private fun selectFreshTrackForBiome(biomeId: String, excludeTrackId: String?): MusicTrack? =
        if (biomeId == "cobbletunes:cave") {
            TrackRegistry.caveAmbienceTrack(excludeTrackId)
        } else {
            TrackRegistry.ambienceTrackFor(
                biomeId = biomeId,
                region = null,
                excludeTrackId = excludeTrackId
            )
        }

    private fun commitBiomeMemoryVisit(biomeId: String) {
        val previousBiomeId = activeBiomeMemoryId
        if (previousBiomeId == biomeId) {
            biomeTrackMemory[biomeId]?.apply {
                leftAtTick = null
                expiryTicks = 0L
                meaningfulTransitionsSinceExit = 0
            }
            return
        }

        if (previousBiomeId != null) {
            biomeTrackMemory[previousBiomeId]?.let { previousMemory ->
                previousMemory.leftAtTick = ambienceMemoryTick
                previousMemory.expiryTicks = randomBiomeMemoryExpiryTicks()
                previousMemory.meaningfulTransitionsSinceExit = 0
                debugLog(
                    "[Biome memory] Left $previousBiomeId; keeping ${previousMemory.track.id} for " +
                        "${previousMemory.expiryTicks / 20L}s or $BIOME_MEMORY_TRANSITION_LIMIT transitions"
                )
            }

            biomeTrackMemory.forEach { (rememberedBiomeId, memory) ->
                if (rememberedBiomeId != biomeId && memory.leftAtTick != null) {
                    memory.meaningfulTransitionsSinceExit++
                }
            }
        }

        biomeTrackMemory[biomeId]?.apply {
            leftAtTick = null
            expiryTicks = 0L
            meaningfulTransitionsSinceExit = 0
        }
        activeBiomeMemoryId = biomeId
    }

    private fun randomBiomeMemoryExpiryTicks(): Long {
        val range = BIOME_MEMORY_MAX_TICKS - BIOME_MEMORY_MIN_TICKS
        return if (range > 0L) {
            BIOME_MEMORY_MIN_TICKS + (Math.random() * (range + 1L).toDouble()).toLong()
        } else {
            BIOME_MEMORY_MIN_TICKS
        }
    }

    private fun refreshPendingTrack(biomeId: String) {
        val track = resolveTrackForBiome(biomeId) ?: return
        if (pendingBiomeId != biomeId || pendingTrack?.id != track.id) {
            debugLog("[Pending] Queued track updated to ${track.id} for biome $biomeId")
        }
        pendingBiomeId = biomeId; pendingTrack = track
    }

    private fun beginPendingSilence(biomeId: String, track: MusicTrack, seconds: Float) {
        pendingBiomeId = biomeId; pendingTrack = track
        pendingSilenceEndsAtMillis = System.currentTimeMillis() + (seconds * 1000).toLong()
    }

    private fun resolvePendingSilenceIfElapsed() {
        val endsAt = pendingSilenceEndsAtMillis ?: return

        // retry until the sound engine is ready
        worldJoinReadyTicks++
        if (worldJoinReadyTicks < WORLD_JOIN_READY_TICKS) return

        if (System.currentTimeMillis() < endsAt) {
            val remaining = (endsAt - System.currentTimeMillis()) / 1000
            if (remaining % 5L == 0L && remaining > 0L) {
                debugLog("[Silence] Waiting ${remaining}s...")
            }
            return
        }
        pendingSilenceEndsAtMillis = null

        val track = pendingTrack ?: run {
            LOGGER.warn("[$MOD_ID] [Silence elapsed] No pending track — nothing to play")
            return
        }
        val biomeId = pendingBiomeId
        pendingTrack = null; pendingBiomeId = null
        biomeId?.let(::commitBiomeMemoryVisit)
        currentBiomeId = biomeId; currentAmbienceTrack = track

        debugLog("[Silence elapsed] Playing ${track.id}")
        if (currentContext == MusicContext.AMBIENCE) play(MusicContext.AMBIENCE, track)
    }

    private fun randomSecondsInRange(min: Float, max: Float): Float {
        val hi = max.coerceAtLeast(min)
        return if (hi > min) min + (hi - min) * Math.random().toFloat() else min
    }


    private fun stopAmbienceAudio() {
        if (currentContext != MusicContext.AMBIENCE) return
        ambienceSegmentStartedAtMillis = null
        stopCurrent()
    }

    private fun isBattleContext(context: MusicContext): Boolean = context in setOf(
        MusicContext.SILENT_BATTLE,
        MusicContext.WILD_BATTLE,
        MusicContext.TRAINER_BATTLE,
        MusicContext.GYM_LEADER_BATTLE,
        MusicContext.ELITE_FOUR_BATTLE,
        MusicContext.CHAMPION_BATTLE,
        MusicContext.PVP_BATTLE,
        MusicContext.FACTION_BATTLE,
        MusicContext.FRONTIER_BRAIN_BATTLE,
        MusicContext.BATTLE_TOWER_BATTLE,
        MusicContext.LEGENDARY_BATTLE
    )

    private fun isWorldOverrideContext(context: MusicContext): Boolean =
        isBattleContext(context) || context == MusicContext.VICTORY

    fun isVolumeSuspended(): Boolean = isMusicMutedNow(MusicContext.WILD_BATTLE)

    fun setEvolutionDucking(active: Boolean, transitionSeconds: Float = 0.35f) {
        if (evolutionDucking == active) return
        evolutionDucking = active
        val multiplier = evolutionVolumeMultiplierFor(currentContext)
        currentSound?.setExternalVolumeMultiplier(multiplier, transitionSeconds)
        debugLog(
            "[Evolution] world music duck=${if (active) "on" else "off"} " +
                "fade=${transitionSeconds}s"
        )
    }

    private fun evolutionVolumeMultiplierFor(context: MusicContext): Float =
        if (evolutionDucking && isEvolutionDuckable(context)) EVOLUTION_DUCK_MULTIPLIER else 1f

    private fun isEvolutionDuckable(context: MusicContext): Boolean =
        !isBattleContext(context) && context != MusicContext.VICTORY && context != MusicContext.MENU

    private fun volumeFor(context: MusicContext): Float = when {
        isWorldOverrideContext(context) -> battleMusicVolume()
        context == MusicContext.MENU -> if (config.replaceMenuMusic) config.musicVolume.coerceAtLeast(0f) else 0f
        config.replaceAmbience -> config.musicVolume.coerceAtLeast(0f) * config.ambienceVolume.coerceIn(0f, 1f)
        else -> 0f
    }

    private fun isMusicMutedNow(context: MusicContext = currentContext): Boolean {
        val minecraftMusicVolume = MinecraftClient.getInstance()
            .options
            .getSoundVolumeOption(SoundCategory.MUSIC)
            .value
            .toFloat()
        return volumeFor(context) <= 0.0001f || minecraftMusicVolume <= 0.0001f
    }

    private fun syncVolumeSuspension() {
        val muted = isMusicMutedNow()
        if (muted == volumeSuspended) return
        volumeSuspended = muted

        if (muted) {
            stopPhysicalSound(0f)
            pendingSilenceEndsAtMillis = null
            pendingBiomeId = null
            pendingTrack = null
            debounceBiomeId = null
            debounceEndsAtMillis = null
            villageCooldownEndsAtMillis = null
            debugLog("[Volume] Music suspended at zero volume")
            return
        }

        debugLog("[Volume] Music restored resuming current context immediately")
        resumeImmediatelyAfterVolume()
    }

    private fun resumeImmediatelyAfterVolume() {
        if (MinecraftClient.getInstance().world == null) {
            if (currentContext == MusicContext.MENU && config.replaceMenuMusic) {
                currentTrack?.let {
                    play(MusicContext.MENU, it, force = true, fadeInSeconds = 0.15f, fadeOutSeconds = 0f)
                }
            }
            return
        }

        if (isWorldOverrideContext(currentContext)) {
            currentTrack?.let { play(currentContext, it, force = true, fadeInSeconds = 0.15f, fadeOutSeconds = 0f) }
            return
        }

        val zoneContext = activeZoneContext
        val zoneTrack = activeZoneTrack
        if (config.replaceAmbience && zoneContext != null && zoneTrack != null) {
            villageCooldownEndsAtMillis = null
            play(zoneContext, zoneTrack, force = true, fadeInSeconds = 0.15f, fadeOutSeconds = 0f)
            return
        }

        if (config.replaceAmbience) {
            val track = currentAmbienceTrack ?: overrideBiomeTrack
            if (track != null) {
                overrideBiomeId = null
                overrideBiomeTrack = null
                pendingSilenceEndsAtMillis = null
                pendingBiomeId = null
                pendingTrack = null
                debounceBiomeId = null
                debounceEndsAtMillis = null
                play(MusicContext.AMBIENCE, track, force = true, fadeInSeconds = 0.15f, fadeOutSeconds = 0f)
                return
            }
        }

    }

    private fun pickFrom(candidates: List<MusicTrack>): MusicTrack? =
        if (config.shuffleAmbienceTracks) candidates.randomOrNull() else candidates.firstOrNull()

    private fun play(
        context: MusicContext,
        track: MusicTrack,
        force: Boolean = false,
        fadeInSeconds: Float = config.crossfadeSeconds,
        fadeOutSeconds: Float = config.crossfadeSeconds
    ) {
        val mc = MinecraftClient.getInstance()
        val sameTrackAudible = currentSound?.let(mc.soundManager::isPlaying) == true
        if (!force && context == currentContext && track.id == currentTrackId && sameTrackAudible) return

        if (currentContext == MusicContext.AMBIENCE) ambienceSegmentStartedAtMillis = null

        stopPhysicalSound(fadeOutSeconds)
        currentContext = context
        currentTrack = track
        currentTrackId = track.id
        currentSoundStartedAtMillis = System.currentTimeMillis()

        if (context == MusicContext.AMBIENCE) {
            ambienceSegmentStartedAtMillis = System.currentTimeMillis()
        }

        volumeSuspended = isMusicMutedNow(context)
        if (volumeSuspended) return

        // missing ogg just stays silent
        if (mc.soundManager.getKeys().none {
                it.toString() == track.soundEvent.id.toString()
            }) {
            debugLog("[Play] Skipping ${track.id} — no sounds registered in resource pack")
            return
        }

        val instance = FadingSoundInstance(
            soundEvent = track.soundEvent,
            targetVolume = volumeFor(context),
            fadeInSeconds = fadeInSeconds,
            looping = track.loop
        )
        instance.setExternalVolumeMultiplier(
            evolutionVolumeMultiplierFor(context),
            transitionSeconds = 0f
        )
        mc.soundManager.play(instance)
        currentSound = instance
    }

    private fun stopPhysicalSound(fadeOutSeconds: Float = config.crossfadeSeconds) {
        val sound = currentSound ?: return
        sound.beginFadeOut(fadeOutSeconds)
        currentSound = null
    }

    private fun stopCurrent(fadeOutSeconds: Float = config.crossfadeSeconds) {
        stopPhysicalSound(fadeOutSeconds)
        currentTrack = null
        currentTrackId = null
    }

    fun stopEverything() {
        resetZoneVisits()
        battleGroup = BattleMusicGroup.STANDARD
        stopCurrent()
        currentContext = MusicContext.AMBIENCE
        activeZoneContext = null
        activeZoneTrack = null
        villageCooldownEndsAtMillis = null
        resetGameCornerQueue()
        lastGameCornerTrackId = null
        overrideBiomeId = null
        overrideBiomeTrack = null
        pendingSilenceEndsAtMillis = null
        pendingTrack = null
        pendingBiomeId = null
        debounceBiomeId = null
        debounceEndsAtMillis = null
    }


}
