package org.lolicode.moemusic.bandcamp

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.lolicode.moemusic.api.IdentifierResolutionResult
import org.lolicode.moemusic.api.LocalizedText
import org.lolicode.moemusic.api.SourceRateLimitException
import org.lolicode.moemusic.api.TrackUnavailableException
import org.lolicode.moemusic.api.UserResult
import org.lolicode.moemusic.api.model.TrackInfo
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull

class BandcampSourceTest {
    @Test
    fun trackUrlParserRequiresAHostedTrackPage() {
        assertEquals(
            "https://artist.bandcamp.com/track/song",
            parseBandcampTrackUrl("https://artist.bandcamp.com/track/song?from=discover"),
        )
        assertNull(parseBandcampTrackUrl("https://artist.bandcamp.com/album/record"))
        assertNull(parseBandcampTrackUrl("https://artist.example.com/track/song"))
        assertNull(parseBandcampTrackUrl("https://artist.bandcamp.com.evil.test/track/song"))
        assertNull(parseBandcampTrackUrl("https://user@artist.bandcamp.com/track/song"))
        assertNull(parseBandcampTrackUrl("https://artist.bandcamp.com/track/" + "a".repeat(2048)))
    }

    @Test
    fun trackPageParserReadsMetadataAndMp3Stream() {
        val html = """<div data-tralbum='{"artist":"Artist","art_id":"42","current":{"title":"Album"},"trackinfo":[{"title":"Song","duration":91.5,"file":{"mp3-128":"https://t4.bcbits.com/stream/42/mp3-128"}}]}'></div>"""
        val parsed = parseBandcampTrackPage(html, "https://artist.bandcamp.com/track/song")

        assertEquals("Song", parsed?.title)
        assertEquals("Artist", parsed?.artist)
        assertEquals(91500L, parsed?.durationMs)
        assertEquals("https://t4.bcbits.com/stream/42/mp3-128", parsed?.mp3Url)
    }

    @Test
    fun trackPageParserRejectsRestrictedAndOversizedData() {
        val restricted = """<div data-tralbum='{"tralbum_subscriber_only":true,"trackinfo":[{"title":"Song","file":{"mp3-128":"https://t4.bcbits.com/stream/42/mp3-128"}}]}'></div>"""
        val oversizedTitle = """<div data-tralbum='{"trackinfo":[{"title":"${"x".repeat(513)}"}]}'></div>"""

        assertNull(parseBandcampTrackPage(restricted, "https://artist.bandcamp.com/track/song")?.mp3Url)
        assertNull(parseBandcampTrackPage(oversizedTitle, "https://artist.bandcamp.com/track/song"))
        assertNull(parseBandcampTrackPage("<div data-tralbum='{}'></div>", "https://evil.test/track/song"))
        assertEquals(false, hasSafeJsonNesting("[".repeat(65) + "]".repeat(65)))
        assertEquals(true, hasSafeJsonNesting("{\"value\":\"[[[\"}"))
    }

    @Test
    fun disablesDeferredMetadataRefreshAndCachesPageBetweenSubmitAndResolve(): Unit = runBlocking {
        val fetches = AtomicInteger(0)
        val now = AtomicLong(1_700_000_000_000L)
        val html = """<div data-tralbum='{"artist":"Artist","art_id":"42","current":{"title":"Album"},"trackinfo":[{"title":"Song","duration":91.5,"file":{"mp3-128":"https://t4.bcbits.com/stream/42/mp3-128?p=0&amp;ts=1&amp;token=abc"}}]}'></div>"""
        val source = BandcampSource(
            initialConfig = BandcampConfig(enabled = true),
            textFetcher = {
                fetches.incrementAndGet()
                html
            },
            clockMs = { now.get() },
        )

        assertFalse(source.supportsDeferredMetadataRefresh)
        assertFalse(source.supportsAutoplay)
        val resolved = assertIs<IdentifierResolutionResult.Resolved>(
            source.resolveIdentifier("https://artist.bandcamp.com/track/song", null)
        )
        assertEquals(1, fetches.get())

        val playback = source.resolve(resolved.track, null)
        assertEquals(1, fetches.get(), "resolve() must reuse cached Bandcamp page without refetching HTML")
        assertEquals("https://t4.bcbits.com/stream/42/mp3-128?p=0&ts=1&token=abc", playback.playback.url)
        assertEquals(1_700_000_000_000L + 600_000L, playback.playback.expiresAtEpochMs)

        // Advance past the 5-minute local HTML cache TTL -> resolve() fetches a fresh page before core's 10m TTL refresh.
        now.addAndGet(300_000L)
        val refreshed = source.resolve(resolved.track, null)
        assertEquals(2, fetches.get(), "resolve() after local page cache expiry must refetch a fresh Bandcamp page")
        assertEquals(now.get() + 600_000L, refreshed.playback.expiresAtEpochMs)
    }

    @Test
    fun rateLimitPropagatesOnResolve(): Unit = runBlocking {
        val source = BandcampSource(
            initialConfig = BandcampConfig(enabled = true),
            textFetcher = { throw SourceRateLimitException() },
            clockMs = { 1_700_000_000_000L },
        )
        val track = TrackInfo("https://artist.bandcamp.com/track/song", "Song", emptyList(), 60_000L) {
            sourceId = BandcampPlugin.SOURCE_ID
        }
        assertFailsWith<SourceRateLimitException> { source.resolve(track, null) }
        Unit
    }

    @Test
    fun disabledSourcePassesForeignUrlsAndBlocksOwnedUrls(): Unit = runBlocking {
        val source = BandcampSource(
            initialConfig = BandcampConfig(enabled = false),
            textFetcher = { error("disabled source must not fetch") },
            clockMs = { 1_700_000_000_000L },
        )

        assertEquals(IdentifierResolutionResult.Pass, source.resolveIdentifier("https://example.com/track/song", null))
        assertEquals(
            IdentifierResolutionResult.Blocked(LocalizedText.key("error.bandcamp.disabled")),
            source.resolveIdentifier("https://artist.bandcamp.com/track/song", null),
        )
        assertEquals(
            IdentifierResolutionResult.Blocked(LocalizedText.key("error.bandcamp.disabled")),
            source.resolveIdentifier("https://artist.bandcamp.com/album/record", null),
        )
    }

    @Test
    fun evictsCachedTrackWhenNearExpiryRefetchReturnsNotFoundOrInvalidPage(): Unit = runBlocking {
        val fetches = AtomicInteger(0)
        val now = AtomicLong(1_700_000_000_000L)
        val validHtml = """<div data-tralbum='{"artist":"Artist","art_id":"42","current":{"title":"Album"},"trackinfo":[{"title":"Song","duration":91.5,"file":{"mp3-128":"https://t4.bcbits.com/stream/42/mp3-128"}}]}'></div>"""
        var responseHtml: String? = validHtml
        val source = BandcampSource(
            initialConfig = BandcampConfig(enabled = true),
            textFetcher = {
                fetches.incrementAndGet()
                responseHtml
            },
            clockMs = { now.get() },
        )

        val resolved = assertIs<IdentifierResolutionResult.Resolved>(
            source.resolveIdentifier("https://artist.bandcamp.com/track/song", null)
        )
        assertEquals(1, fetches.get())

        // Advance into near-expiry margin so resolve() refetches, then return 404.
        now.addAndGet(480_000L)
        responseHtml = null
        assertFailsWith<TrackUnavailableException> { source.resolve(resolved.track, null) }
        assertEquals(2, fetches.get())

        // Stale cache entry must have been evicted so getTrackInfo() does not serve stale data.
        val infoAfter404 = assertIs<UserResult.Success<TrackInfo?>>(source.getTrackInfo(resolved.track.id, null))
        assertNull(infoAfter404.value)
        assertEquals(3, fetches.get())
    }

    @Test
    fun updateConfigPreventsStaleInFlightFetchFromPopulatingCache(): Unit = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val fetches = AtomicInteger(0)
        val html = """<div data-tralbum='{"artist":"Artist","art_id":"42","current":{"title":"Album"},"trackinfo":[{"title":"Song","duration":91.5,"file":{"mp3-128":"https://t4.bcbits.com/stream/42/mp3-128"}}]}'></div>"""
        val source = BandcampSource(
            initialConfig = BandcampConfig(enabled = true),
            textFetcher = {
                val n = fetches.incrementAndGet()
                if (n == 1) {
                    started.complete(Unit)
                    release.await()
                }
                html
            },
            clockMs = { 1_700_000_000_000L },
        )

        val inFlight = async { source.getTrackInfo("https://artist.bandcamp.com/track/song", null) }
        started.await()
        source.updateConfig(BandcampConfig(enabled = true))
        release.complete(Unit)
        inFlight.await()

        // Next call must not see stale pre-update entry in cache.
        assertIs<UserResult.Success<TrackInfo?>>(source.getTrackInfo("https://artist.bandcamp.com/track/song", null))
        assertEquals(2, fetches.get())
    }
}
