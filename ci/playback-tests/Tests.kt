package dev.ragnarok.fenrir.media.music
import android.content.Context
import androidx.media3.exoplayer.source.ShuffleOrder
import de.maxr1998.modernpreferences.PreferenceScreen
import dev.ragnarok.fenrir.model.Audio
import dev.ragnarok.fenrir.util.PersistentShuffle as P
import dev.ragnarok.fenrir.util.PlaybackTrace
import dev.ragnarok.fenrir.util.PlaylistSnapshotBuffer
import dev.ragnarok.fenrir.util.MyMusicPolicy as M
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import kotlin.random.Random

fun hydrateAgain() {
    for (name in listOf("playedMem", "maxMem")) {
        val field = P.javaClass.getDeclaredField(name).apply { isAccessible = true }
        (field.get(P) as MutableMap<*, *>).clear()
    }
}
fun indexes(order: ShuffleOrder): List<Int> {
    val result = mutableListOf<Int>()
    var index = order.getFirstIndex()
    while (index != -1) {
        check(index !in result) { "cyclic permutation" }
        result.add(index); index = order.getNextIndex(index)
    }
    check(result.size == order.getLength())
    return result
}
private fun load(ctx: Context): PlaybackResumeStore.Snapshot? {
    val done = CountDownLatch(1)
    var result: PlaybackResumeStore.Snapshot? = null
    PlaybackResumeStore.loadAsync(ctx) { result = it; done.countDown() }
    check(done.await(10, TimeUnit.SECONDS)); return result
}
fun main() {
    try { runTests() } catch (t: Throwable) { t.printStackTrace(); kotlin.system.exitProcess(1) }
}
private fun runTests() {
    // Mark only at two thirds; a seek past the threshold is intentionally valid.
    check(!dev.ragnarok.fenrir.util.PlaybackProgress.reachedTwoThirds(1999, 3000))
    check(dev.ragnarok.fenrir.util.PlaybackProgress.reachedTwoThirds(2000, 3000))
    check(dev.ragnarok.fenrir.util.PlaybackProgress.reachedTwoThirds(2700, 3000))
    check(!dev.ragnarok.fenrir.util.PlaybackProgress.reachedTwoThirds(0, -1))
    check(dev.ragnarok.fenrir.util.PlaybackProgress.reachedTwoThirds(Long.MAX_VALUE, Long.MAX_VALUE))
    // A partial or rejected download cannot be committed as a full snapshot.
    val staged = dev.ragnarok.fenrir.util.PlaylistSnapshotBuffer<Audio>(P::keyOf)
    val cached = listOf(Audio(80), Audio(81))
    staged.addPage(0, listOf(Audio(1), Audio(2), Audio(2)))
    check(staged.offset == 3 && !staged.complete)
    check(runCatching { staged.result() }.isFailure && cached.size == 2)
    check(runCatching { staged.addPage(3, listOf(Audio(1))) }.isFailure)
    staged.addPage(3, listOf(Audio(3)))
    staged.addPage(4, emptyList())
    check(staged.result().map { it.id } == listOf(1, 2, 3))
    check(runCatching { staged.addPage(4, emptyList()) }.isFailure)
    val ctx = Context()
    val tracks = (0..19).map { Audio(it) }
    var assertions = 0
    // Arbitrary restores/rebuilds, selected played or unplayed: all remaining strictly
    // AFTER current, all history BEFORE it; no played track can leak into future suffix.
    repeat(1000) { iteration ->
        val r = Random(iteration)
        val source = "random_$iteration"
        val played = tracks.indices.filter { r.nextBoolean() }.toSet()
        played.forEach { P.markPlayed(ctx, source, tracks[it]) }
        val current = r.nextInt(tracks.size)
        val order = P.buildOrder(ctx, source, tracks, current).toList()
        check(order.toSet() == tracks.indices.toSet())
        val suffix = order.drop(order.indexOf(current) + 1)
        check(suffix.toSet() == (tracks.indices.toSet() - played - current))
        assertions += 2
    }
    // Failed tracks remain unplayed, are postponed after other eligible tracks,
    // and do not trigger a pass reset even when all other tracks are heard.
    val deferredSource = "deferred"
    P.confirmSnapshot(ctx, deferredSource, tracks.take(4))
    P.markPlayed(ctx, deferredSource, tracks[0])
    val deferred = setOf(P.keyOf(tracks[1]))
    val deferredOrder = P.buildOrder(ctx, deferredSource, tracks.take(4), 0, deferred).toList()
    check(deferredOrder.drop(1).take(2).toSet() == setOf(2, 3))
    check(deferredOrder.last() == 1 && !P.wasPlayed(ctx, deferredSource, tracks[1]))
    P.markPlayed(ctx, deferredSource, tracks[2]); P.markPlayed(ctx, deferredSource, tracks[3])
    check(!P.isPassComplete(ctx, deferredSource, tracks.take(4)))
    check(!P.wasPlayed(ctx, deferredSource, tracks[1]))

    // Mid-song appends, restart/re-hydration, independence between sources.
    val source = "append_restore"
    P.markPlayed(ctx, source, tracks[0]); P.markPlayed(ctx, source, tracks[2])
    P.buildOrder(ctx, source, tracks.take(5), 2)
    hydrateAgain()
    val expanded = P.buildOrder(ctx, source, tracks, 2).toList()
    check(expanded.drop(expanded.indexOf(2) + 1).toSet() == tracks.indices.toSet() - setOf(0, 2))
    check(P.buildOrder(ctx, "other", tracks, 2).toList().first() == 2)
    // Partial known queue must not reset the completed prefix.
    val partial = "partial"
    P.buildOrder(ctx, partial, tracks, 0)
    tracks.take(5).forEach { P.markPlayed(ctx, partial, it) }
    check(!P.isPassComplete(ctx, partial, tracks.take(5)))
    check(P.buildOrder(ctx, partial, tracks.take(5), 0).last() == 0)
    // End-of-pass only after ALL have been visited; next build starts a new pass.
    val cycle = "cycle"
    P.confirmSnapshot(ctx, cycle, tracks)
    P.buildOrder(ctx, cycle, tracks, 0)
    tracks.dropLast(1).forEach { P.markPlayed(ctx, cycle, it) }
    check(!P.isPassComplete(ctx, cycle, tracks))
    P.markPlayed(ctx, cycle, tracks.last()); check(P.isPassComplete(ctx, cycle, tracks))
    check(P.buildOrder(ctx, cycle, tracks, 8).first() == 8)
    check(!P.isPassComplete(ctx, cycle, tracks))
    // Commas in a local URL survive the NEW storage format and memory loss.
    val comma = Audio(99, isLocal = true, url = "file:///music/a,b.mp3")
    P.markPlayed(ctx, "comma", comma); hydrateAgain()
    check(P.buildOrder(ctx, "comma", listOf(comma, tracks[0]), 1).toList() == listOf(0, 1))
    // Legacy visit-only state cannot prove two-thirds listening and must not migrate.
    PreferenceScreen.getPreferences(ctx).edit().putString("ci_shuffle_played_legacy", "0_1,2_1")
    hydrateAgain()
    val legacyOrder = P.buildOrder(ctx, "legacy", tracks, 2).toList()
    check(legacyOrder.drop(legacyOrder.indexOf(2) + 1).toSet() == tracks.indices.toSet() - setOf(2))
    check(P.keyOf(Audio(10, artist = "Artist", title = "Song")) ==
        P.keyOf(Audio(20, isLocal = true, url = "file:///song", artist = " artist ", title = "SONG")))
    // Size alone is never enough to prove that a playlist is complete.
    val unknown = "unknown_complete"
    tracks.take(5).forEach { P.markPlayed(ctx, unknown, it) }
    check(!P.isPassComplete(ctx, unknown, tracks.take(5)))
    P.confirmSnapshot(ctx, unknown, tracks)
    check(!P.isPassComplete(ctx, unknown, tracks.take(5)))
    // A smaller, confirmed current library replaces an obsolete inflated max.
    P.confirmSnapshot(ctx, unknown, tracks.take(5))
    check(P.isPassComplete(ctx, unknown, tracks.take(5)))
    // Visiting many other sources must not evict an old listening history.
    P.markPlayed(ctx, "keep_old_source", tracks[0])
    repeat(40) { P.markPlayed(ctx, "other_source_$it", tracks[1]) }
    hydrateAgain()
    check(P.wasPlayed(ctx, "keep_old_source", tracks[0]))
    // Online identity must not change when URL is refreshed or replaced by a local copy.
    check(P.keyOf(Audio(7, url = "https://old")) == P.keyOf(Audio(7, url = "file:///cached")))
    assertions += 12
    // Validate real extracted production MusicShuffleOrder with range moves in both
    // directions, empty moves, insertion/removal, and inverse index navigation.
    repeat(500) { seed ->
        val random = Random(seed)
        val n = random.nextInt(1, 50)
        val original = MusicPlaybackService.MusicShuffleOrder(n, seed.toLong())
        val old = indexes(original)
        val from = random.nextInt(n + 1); val end = random.nextInt(from, n + 1)
        val dest = random.nextInt(n - (end - from) + 1)
        val playlist = (0 until n).toMutableList()
        val moved = playlist.subList(from, end).toList()
        repeat(end - from) { playlist.removeAt(from) }; playlist.addAll(dest, moved)
        val changed = original.cloneAndMove(from, end, dest)
        check(indexes(changed).map { playlist[it] } == old)
        val next = indexes(changed)
        next.zipWithNext().forEach { (a, b) -> check(changed.getPreviousIndex(b) == a) }
        val inserted = original.cloneAndInsert(n / 2, 3)
        check(indexes(inserted).toSet() == (0 until n + 3).toSet())
        check(indexes(inserted.cloneAndRemove(n / 2, n / 2 + 3)) == old)
        check(indexes(original.cloneAndClear()).isEmpty())
        assertions += 5
    }
    // REAL production store, fixture Audio serialization, Android prefs/AtomicFile contract
    // stubs: payload roundtrip, identity pairing, stale index repair, missing-key fallback.
    val resume = Context()
    PlaybackResumeStore.saveQueue(resume, tracks, "my_queue")
    PlaybackResumeStore.saveState(resume, 99, 45678, tracks[7])
    val snapshot = load(resume)!!
    check(snapshot.index == 7 && snapshot.positionMs == 45678L && snapshot.queueId == "my_queue")
    val raw = File(resume.filesDir, "player_resume_queue.json").readText()
    check(raw.contains("\"queueId\":\"my_queue\""))
    PlaybackResumeStore.saveState(resume, 0, 1000, Audio(999))
    check(load(resume)!!.let { it.index == 0 && it.positionMs == 0L })
    // Legacy bare-array queue remains readable.
    val legacyCtx = Context()
    File(legacyCtx.filesDir, "player_resume_queue.json").writeText("[{\"id\":42}]")
    legacyCtx.getSharedPreferences("player_resume_state", 0).edit().apply {
        putBoolean("has_queue", true); putString("queue_id", "legacy_queue")
    }
    check(load(legacyCtx)!!.let { it.audios[0].id == 42 && it.queueId == "legacy_queue" })
    // REAL logger + export: valid JSONL, daily files, intra-day bounded rotation, 14-day retention, manual clear.
    repeat(9000) { PlaybackTrace.event(resume, "rotation_test", "padding" to "x".repeat(2000)) }
    val exported = CountDownLatch(1)
    var zip: File? = null
    PlaybackTrace.export(resume) { zip = it; exported.countDown() }
    check(exported.await(30, TimeUnit.SECONDS))
    val today = java.time.LocalDate.now()
    ZipFile(zip!!).use { archive ->
        check(archive.size() == 4)
        val names = archive.entries().asSequence().map { it.name }.toList()
        check(names == listOf(
            "playback-$today.3.jsonl",
            "playback-$today.2.jsonl",
            "playback-$today.1.jsonl",
            "playback-$today.jsonl"
        ))
        archive.entries().asSequence().forEach { entry ->
            check(entry.size <= 4L * 1024 * 1024)
            archive.getInputStream(entry).bufferedReader().useLines { lines ->
                lines.forEach { check(org.json.JSONObject(it).getInt("schema") == 1) }
            }
        }
    }
    // 14-day retention & chronological ordering across days + legacy files.
    val traceDir = PlaybackTrace.directory(resume)
    val oldDay = today.minusDays(PlaybackTrace.RETENTION_DAYS)
    val recentDay = today.minusDays(PlaybackTrace.RETENTION_DAYS - 1)
    val oldDated = File(traceDir, "playback-$oldDay.jsonl").apply { writeText("{\"schema\":1}\n") }
    val oldSegment = File(traceDir, "playback-$oldDay.1.jsonl").apply { writeText("{\"schema\":1}\n") }
    val recentDated = File(traceDir, "playback-$recentDay.jsonl").apply { writeText("{\"schema\":1}\n") }
    val oldLegacy = File(traceDir, "playback-3.jsonl").apply {
        writeText("{\"schema\":1}\n")
        setLastModified(System.currentTimeMillis() - (PlaybackTrace.RETENTION_DAYS + 1) * 86_400_000L)
    }
    val freshLegacy = File(traceDir, "playback-0.jsonl").apply { writeText("{\"schema\":1}\n") }
    PlaybackTrace.pruneExpired(traceDir, today, System.currentTimeMillis())
    check(!oldDated.exists() && !oldSegment.exists() && !oldLegacy.exists())
    check(recentDated.exists() && freshLegacy.exists())
    val orderedNames = PlaybackTrace.listOrderedFiles(traceDir).map { it.name }
    check(orderedNames.first() == freshLegacy.name)
    check(orderedNames[1] == recentDated.name)
    check(orderedNames.last() == "playback-$today.jsonl")
    // Manual clear deletes all trace files and cached zip and re-arms process_start.
    val cleared = CountDownLatch(1)
    var clearOk = false
    PlaybackTrace.clear(resume) { clearOk = it; cleared.countDown() }
    check(cleared.await(30, TimeUnit.SECONDS) && clearOk)
    check((traceDir.listFiles()?.size ?: 0) == 0 && !zip!!.exists())
    PlaybackTrace.event(resume, "after_clear")
    val exportedAfterClear = CountDownLatch(1)
    var zip2: File? = null
    PlaybackTrace.export(resume) { zip2 = it; exportedAfterClear.countDown() }
    check(exportedAfterClear.await(30, TimeUnit.SECONDS))
    ZipFile(zip2!!).use { archive ->
        check(archive.size() == 1)
        val lines = archive.getInputStream(archive.entries().nextElement()).bufferedReader().readLines()
        check(lines.any { org.json.JSONObject(it).getString("event") == "process_start" })
        check(lines.any { org.json.JSONObject(it).getString("event") == "after_clear" })
    }
    assertions += 16
    // Explicit tap on a history row (field log 2026-10-30): the old order continued through
    // history; re-anchoring on the tapped track leaves only unplayed tracks after it.
    val tap = "explicit_tap"
    P.buildOrder(ctx, tap, tracks, 0)
    (0..9).forEach { P.markPlayed(ctx, tap, tracks[it]) }
    val before = P.buildOrder(ctx, tap, tracks, 15).toList()
    val tapped = before.first()
    check(tapped in 0..9)
    check(before.drop(1).take(5).all { it in 0..9 }) // what the field log showed
    check(M.reanchorOnExplicitSelection(true, tap) && !M.reanchorOnExplicitSelection(false, tap) &&
        !M.reanchorOnExplicitSelection(true, null))
    P.markPlayed(ctx, tap, tracks[15]) // the service marks the current track after building
    val after = P.buildOrder(ctx, tap, tracks, tapped).toList()
    check(after.drop(after.indexOf(tapped) + 1).toSet() == (10..19).toSet() - 15)
    assertions += 4
    // «Моя музыка+оффлайн»: musicDir files never become standalone entries; user folder files
    // do (also when nested in musicDir); percent-encoded file URLs; caching gate.
    val dl = "/storage/emulated/0/Music/Fenrir"
    val own = "/storage/emulated/0/MyMusic"
    check(!M.keepAsUnifiedExtra("file://$dl/Artist%20-%20Song.mp3", dl, own))
    check(!M.keepAsUnifiedExtra("file://$dl/sub/%D0%90%D0%91.mp3", dl, own))
    check(!M.keepAsUnifiedExtra("file://$dl/x.mp3", "$dl/", own))
    check(M.keepAsUnifiedExtra("file://$own/a.mp3", dl, own))
    check(M.keepAsUnifiedExtra("file://$dl/mine/a.mp3", dl, "$dl/mine"))
    check(M.keepAsUnifiedExtra("file://${dl}2/a.mp3", dl, own)) // prefix, not a subfolder
    check(M.keepAsUnifiedExtra("content://media/external/audio/1", dl, own))
    check(!M.keepAsUnifiedExtra("file://$dl/a.mp3", dl, null))
    check(M.filePath("file:///a/B%20c.mp3") == "/a/B c.mp3")
    check(M.shouldTransparentCache("myaudio_7", 7) && !M.shouldTransparentCache(null, 7) &&
        !M.shouldTransparentCache("playlist_7_1", 7) && !M.shouldTransparentCache("myaudio_8", 7))
    assertions += 10
    // Per-source resume state survives switching to another queue.
    val permCtx = Context()
    PlaybackResumeStore.saveQueue(permCtx, tracks, "myaudio_7")
    PlaybackResumeStore.saveState(permCtx, 5, 123456L, tracks[5], "myaudio_7")
    val localTrack = Audio(0, isLocal = true, url = "file:///storage/emulated/0/Music/Demo.mp3")
    PlaybackResumeStore.saveQueue(permCtx, listOf(localTrack), "localaudio_7_1")
    PlaybackResumeStore.saveState(permCtx, 0, 54321L, localTrack, "localaudio_7_1")
    val permSrc = PlaybackResumeStore.loadSourceState(permCtx, "myaudio_7")!!
    check(permSrc.shuffleKey == P.keyOf(tracks[5]) && permSrc.positionMs == 123456L)
    val localSrc = PlaybackResumeStore.loadSourceState(permCtx, "localaudio_7_1")!!
    check(localSrc.shuffleKey == P.keyOf(localTrack) && localSrc.positionMs == 54321L)
    // PlaylistSnapshotBuffer: deduplicates across pages, requires empty end page, and rejects offset regressions.
    val buf = PlaylistSnapshotBuffer(P::keyOf)
    buf.addPage(0, listOf(tracks[0], tracks[1]))
    buf.addPage(2, listOf(tracks[1], tracks[2]))
    val prematureResult = try {
        buf.result()
        false
    } catch (_: IllegalStateException) {
        true
    }
    check(prematureResult)
    buf.addPage(4, emptyList<Audio>())
    check(buf.offset == 4 && buf.result().map { it.id } == listOf(0, 1, 2))
    val badOffset = try {
        buf.addPage(1, emptyList<Audio>())
        false
    } catch (_: IllegalStateException) {
        true
    }
    check(badOffset)
    assertions += 4

    // Bluetooth auto-play prompt policy: 4s countdown, single-shot gate, debounce, disconnect cancel,
    // and shared permanent queue resolution.
    check(dev.ragnarok.fenrir.util.BluetoothAutoPlayPolicy.COUNTDOWN_MS == 4_000L)
    check(dev.ragnarok.fenrir.util.BluetoothAutoPlayPolicy.remainingSecondsCeil(4_000L) == 4)
    check(dev.ragnarok.fenrir.util.BluetoothAutoPlayPolicy.remainingSecondsCeil(3_001L) == 4)
    check(dev.ragnarok.fenrir.util.BluetoothAutoPlayPolicy.remainingSecondsCeil(3_000L) == 3)
    check(dev.ragnarok.fenrir.util.BluetoothAutoPlayPolicy.remainingSecondsCeil(1L) == 1)
    check(dev.ragnarok.fenrir.util.BluetoothAutoPlayPolicy.remainingSecondsCeil(0L) == 0)
    check(dev.ragnarok.fenrir.util.BluetoothAutoPlayPolicy.remainingSecondsCeil(-100L) == 0)

    val gate = dev.ragnarok.fenrir.util.BluetoothAutoPlayPolicy.PromptGate(debounceMs = 10_000L)
    check(gate.tryBegin(1_000L, enabled = false, alreadyPlaying = false, inCall = false) == null)
    check(gate.tryBegin(1_000L, enabled = true, alreadyPlaying = true, inCall = false) == null)
    check(gate.tryBegin(1_000L, enabled = true, alreadyPlaying = false, inCall = true) == null)
    val tok1 = gate.tryBegin(1_000L, enabled = true, alreadyPlaying = false, inCall = false)
    check(tok1 != null && gate.isActive())
    check(gate.tryBegin(1_500L, enabled = true, alreadyPlaying = false, inCall = false) == null)
    check(!gate.finish(tok1 + 99L) && gate.isActive())
    check(gate.finish(tok1) && !gate.isActive())
    check(!gate.finish(tok1))
    // Debounce suppresses duplicate events within 10s, allows after window expires.
    check(gate.tryBegin(5_000L, enabled = true, alreadyPlaying = false, inCall = false) == null)
    val tok2 = gate.tryBegin(11_500L, enabled = true, alreadyPlaying = false, inCall = false)
    check(tok2 != null && tok2 > tok1)
    // Disconnect cancels active prompt and clears debounce so reconnect triggers right away.
    check(gate.onDisconnected() == tok2 && !gate.isActive())
    check(!gate.finish(tok2))
    val tok3 = gate.tryBegin(12_000L, enabled = true, alreadyPlaying = false, inCall = false)
    check(tok3 != null && tok3 > tok2)
    gate.abort(tok3)
    check(!gate.isActive())
    check(gate.tryBegin(12_100L, enabled = true, alreadyPlaying = false, inCall = false) != null)

    val myList = listOf(Audio(1, 10), Audio(2, 10), Audio(3, 10))
    val otherPlaylist = listOf(Audio(99, 20))
    val myQueueId = dev.ragnarok.fenrir.util.MyMusicPolicy.myAudioQueueId(10)
    // Resumes permanent My Music queue even when last played queue was another playlist.
    val planAfterOther = dev.ragnarok.fenrir.util.BluetoothAutoPlayPolicy.resolvePermanentQueueStart(
        queueId = myQueueId,
        primaryList = myList,
        savedQueueId = "playlist_10_5",
        savedAudios = otherPlaylist,
        savedIndex = 0,
        savedPositionMs = 99_000L,
        sourceShuffleKey = dev.ragnarok.fenrir.util.PersistentShuffle.keyOf(myList[1]),
        sourcePositionMs = 42_000L,
        keyOf = dev.ragnarok.fenrir.util.PersistentShuffle::keyOf
    )
    check(planAfterOther.audios.size == 3 && planAfterOther.startIndex == 1 && planAfterOther.startPositionMs == 42_000L)
    // Falls back to saved My Music snapshot when primaryList is empty.
    val planFromSaved = dev.ragnarok.fenrir.util.BluetoothAutoPlayPolicy.resolvePermanentQueueStart(
        queueId = myQueueId,
        primaryList = emptyList(),
        savedQueueId = myQueueId,
        savedAudios = myList,
        savedIndex = 2,
        savedPositionMs = 15_000L,
        sourceShuffleKey = null,
        sourcePositionMs = null,
        keyOf = dev.ragnarok.fenrir.util.PersistentShuffle::keyOf
    )
    check(planFromSaved.audios.size == 3 && planFromSaved.startIndex == 2 && planFromSaved.startPositionMs == 15_000L)
    // Missing track resets cleanly to index 0, pos 0.
    val planMissing = dev.ragnarok.fenrir.util.BluetoothAutoPlayPolicy.resolvePermanentQueueStart(
        queueId = myQueueId,
        primaryList = myList,
        savedQueueId = null,
        savedAudios = null,
        savedIndex = 0,
        savedPositionMs = 0L,
        sourceShuffleKey = "10_999",
        sourcePositionMs = 30_000L,
        keyOf = dev.ragnarok.fenrir.util.PersistentShuffle::keyOf
    )
    check(planMissing.startIndex == 0 && planMissing.startPositionMs == 0L)
    assertions += 24

    // CrossfadePolicy: next-track preloading window, trigger window, short/repeat-one guards, equal-power gains.
    check(dev.ragnarok.fenrir.util.CrossfadePolicy.sanitizeDurationMs(-500L) == 0L)
    check(dev.ragnarok.fenrir.util.CrossfadePolicy.sanitizeDurationMs(3_000L) == 3_000L)
    check(dev.ragnarok.fenrir.util.CrossfadePolicy.sanitizeDurationMs(50_000L) == 10_000L)
    check(!dev.ragnarok.fenrir.util.CrossfadePolicy.isTrackEligible(0L, 180_000L))
    check(!dev.ragnarok.fenrir.util.CrossfadePolicy.isTrackEligible(3_000L, 7_500L))
    check(dev.ragnarok.fenrir.util.CrossfadePolicy.isTrackEligible(3_000L, 180_000L))
    check(dev.ragnarok.fenrir.util.CrossfadePolicy.shouldPreloadNext(
        isPlaying = true, crossfadeMs = 3_000L, repeatMode = 0,
        positionMs = 165_000L, durationMs = 180_000L, currentIndex = 1, nextIndex = 5
    ))
    check(!dev.ragnarok.fenrir.util.CrossfadePolicy.shouldPreloadNext(
        isPlaying = true, crossfadeMs = 3_000L, repeatMode = 0,
        positionMs = 150_000L, durationMs = 180_000L, currentIndex = 1, nextIndex = 5
    ))
    check(!dev.ragnarok.fenrir.util.CrossfadePolicy.shouldPreloadNext(
        isPlaying = true, crossfadeMs = 3_000L, repeatMode = 1,
        positionMs = 170_000L, durationMs = 180_000L, currentIndex = 1, nextIndex = 5
    ))
    check(!dev.ragnarok.fenrir.util.CrossfadePolicy.shouldTriggerCrossfade(
        isPlaying = true, crossfadeMs = 3_000L, repeatMode = 0,
        positionMs = 177_000L, durationMs = 180_000L, currentIndex = 1, nextIndex = 5, nextReady = false
    ))
    check(dev.ragnarok.fenrir.util.CrossfadePolicy.shouldTriggerCrossfade(
        isPlaying = true, crossfadeMs = 3_000L, repeatMode = 0,
        positionMs = 177_000L, durationMs = 180_000L, currentIndex = 1, nextIndex = 5, nextReady = true
    ))
    val g0 = dev.ragnarok.fenrir.util.CrossfadePolicy.equalPowerGains(0f)
    val gMid = dev.ragnarok.fenrir.util.CrossfadePolicy.equalPowerGains(0.5f)
    val g1 = dev.ragnarok.fenrir.util.CrossfadePolicy.equalPowerGains(1f)
    check(g0.first > 0.999f && g0.second < 0.001f)
    check(kotlin.math.abs(gMid.first * gMid.first + gMid.second * gMid.second - 1f) < 0.001f)
    check(g1.first < 0.001f && g1.second > 0.999f)
    assertions += 14
    println("PASS: $assertions grouped checks; 1000 pass rebuilds, 500 permutation mutations, resume/store/rotation, explicit re-anchor, My Music policy, Bluetooth auto-play policy, crossfade policy")
    kotlin.system.exitProcess(0) // Production stores deliberately use process-lived executors.
}
