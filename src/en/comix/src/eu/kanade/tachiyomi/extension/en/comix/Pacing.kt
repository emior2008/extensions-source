package eu.kanade.tachiyomi.extension.en.comix

import android.content.SharedPreferences
import android.widget.Toast
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import kotlinx.coroutines.delay
import java.util.Locale
import kotlin.random.Random

/** Preference keys and defaults for the chapter-fetch options ported from Comix Test. */
object FetchPrefs {
    const val UPLOAD_SORT = "pref_chapter_upload_sort"
    const val FAST_SKIP = "pref_fast_fetch_skip"
    const val BATCH = "pref_chapter_batch_size"
    const val GAP_MIN = "pref_request_gap_min_ms"
    const val GAP_MAX = "pref_request_gap_max_ms"
    const val SEPARATE = "pref_separate_series_gap"
    const val SERIES_MIN = "pref_series_gap_min_ms"
    const val SERIES_MAX = "pref_series_gap_max_ms"
    const val NO_FIRST_PAGE = "pref_no_first_page_pacing"
    const val NO_FIRST_UPLOAD = "pref_skip_first_upload_wait"

    const val DEFAULT_BATCH = 100
    const val DEFAULT_GAP_MIN = 2500L
    const val DEFAULT_GAP_MAX = 5000L

    val BATCH_CHOICES = listOf(20, 30, 40, 50, 75, 100)
    val GAP_CHOICES = listOf(750L, 1000L, 1250L, 1500L, 1750L, 2000L, 2500L, 3000L, 4000L, 5000L, 7500L, 10000L)
    val SERIES_CHOICES = listOf(0L, 250L, 500L) + GAP_CHOICES

    fun uploadSort(prefs: SharedPreferences) = prefs.getBoolean(UPLOAD_SORT, true)

    fun fastSkip(prefs: SharedPreferences) = prefs.getBoolean(FAST_SKIP, true)

    fun batch(prefs: SharedPreferences): Int = prefs.getString(BATCH, DEFAULT_BATCH.toString())
        ?.toIntOrNull()
        ?.takeIf { it in BATCH_CHOICES }
        ?: DEFAULT_BATCH
}

/** A validated snapshot of the pacing preferences, read once per chapter fetch. */
class PacingSettings(
    val withinMin: Long,
    val withinMax: Long,
    val separate: Boolean,
    val betweenMin: Long,
    val betweenMax: Long,
    val noFirstPage: Boolean,
    val noFirstUpload: Boolean,
) {
    companion object {
        private fun SharedPreferences.millis(key: String, fallback: Long) = getString(key, fallback.toString())?.toLongOrNull() ?: fallback

        fun read(prefs: SharedPreferences): PacingSettings {
            var withinMin = prefs.millis(FetchPrefs.GAP_MIN, FetchPrefs.DEFAULT_GAP_MIN)
            var withinMax = prefs.millis(FetchPrefs.GAP_MAX, FetchPrefs.DEFAULT_GAP_MAX)
            if (withinMin !in FetchPrefs.GAP_CHOICES || withinMax !in FetchPrefs.GAP_CHOICES || withinMax < withinMin) {
                withinMin = FetchPrefs.DEFAULT_GAP_MIN
                withinMax = FetchPrefs.DEFAULT_GAP_MAX
            }
            var betweenMin = prefs.millis(FetchPrefs.SERIES_MIN, FetchPrefs.DEFAULT_GAP_MIN)
            var betweenMax = prefs.millis(FetchPrefs.SERIES_MAX, FetchPrefs.DEFAULT_GAP_MAX)
            if (betweenMin !in FetchPrefs.SERIES_CHOICES || betweenMax !in FetchPrefs.SERIES_CHOICES || betweenMax < betweenMin) {
                betweenMin = FetchPrefs.DEFAULT_GAP_MIN
                betweenMax = FetchPrefs.DEFAULT_GAP_MAX
            }
            return PacingSettings(
                withinMin = withinMin,
                withinMax = withinMax,
                separate = prefs.getBoolean(FetchPrefs.SEPARATE, false),
                betweenMin = betweenMin,
                betweenMax = betweenMax,
                noFirstPage = prefs.getBoolean(FetchPrefs.NO_FIRST_PAGE, false),
                noFirstUpload = prefs.getBoolean(FetchPrefs.NO_FIRST_UPLOAD, false),
            )
        }
    }
}

/**
 * Chapter-request spacing, ported from Comix Test's RequestPacing and RequestConfig.
 *
 * Shared mode (default): one timer for every chapter request, like the original extension.
 * Separate mode: a timer per series plus a gap when switching between series.
 * Times are monotonic nanoseconds; comparisons use subtraction so wraparound is harmless.
 */
object ChapterPacer {
    private val lock = Any()
    private var sharedNext: Long? = null
    private val schedule = SeriesSchedule()

    private fun later(a: Long, b: Long) = if (a - b > 0) a else b

    private fun nanos(minMs: Long, maxMs: Long): Long {
        val ms = if (maxMs > minMs) Random.nextLong(minMs, maxMs + 1) else minMs
        return ms * 1_000_000L
    }

    /**
     * Waits for this series' slot. [immediate] skips the wait but still reserves the
     * spacing that the following requests must respect.
     */
    suspend fun await(series: String, settings: PacingSettings, immediate: Boolean) {
        val wait = synchronized(lock) {
            val now = System.nanoTime()
            val within = nanos(settings.withinMin, settings.withinMax)
            if (settings.separate) {
                if (immediate) {
                    schedule.reserveImmediate(series, now, within)
                    0L
                } else {
                    schedule.reserve(series, now, within, nanos(settings.betweenMin, settings.betweenMax))
                }
            } else {
                val previous = sharedNext
                val start = if (immediate || previous == null) now else later(now, previous)
                val following = start + within
                sharedNext = if (previous == null) following else later(previous, following)
                start - now
            }
        }
        if (wait > 0) delay(wait / 1_000_000L + 1)
    }

    private class SeriesSchedule {
        private val next = HashMap<String, Long>()
        private var lastSeries: String? = null
        private var lastStart = 0L
        private var overflowNext = 0L
        private var hasOverflow = false

        private fun pruneIfFull(series: String, now: Long) {
            if (!next.containsKey(series) && next.size >= LIMIT) {
                next.entries.removeAll { it.value - now <= 0 }
            }
        }

        fun reserveImmediate(series: String, now: Long, within: Long) {
            val same = next[series]
            pruneIfFull(series, now)
            val overflow = same == null && next.size >= LIMIT
            var following = now + within
            if (same != null) following = later(following, same)
            if (overflow) {
                overflowNext = if (hasOverflow) later(overflowNext, following) else following
                hasOverflow = true
            } else {
                next[series] = following
            }
            // Never move an already reserved future switching deadline backwards.
            lastStart = if (lastSeries == null) now else later(lastStart, now)
            lastSeries = series
        }

        fun reserve(series: String, now: Long, within: Long, between: Long): Long {
            val same = next[series]
            pruneIfFull(series, now)
            val overflow = same == null && next.size >= LIMIT
            var start = now
            if (same != null) {
                start = later(start, same)
            } else if (hasOverflow) {
                start = later(start, overflowNext)
            }
            if (lastSeries != null && lastSeries != series) start = later(start, lastStart + between)
            if (overflow) {
                overflowNext = start + within
                hasOverflow = true
            } else {
                next[series] = start + within
            }
            lastSeries = series
            lastStart = start
            return start - now
        }

        private fun later(a: Long, b: Long) = if (a - b > 0) a else b

        companion object {
            private const val LIMIT = 128
        }
    }
}

private fun seconds(ms: Long) = if (ms == 0L) "0 seconds" else String.format(Locale.ROOT, "%.2f seconds", ms / 1000.0)

/** Adds the chapter-fetch and request-pacing settings to the extension's settings screen. */
internal fun addFetchPreferences(screen: PreferenceScreen, prefs: SharedPreferences) {
    val context = screen.context
    val category = PreferenceCategory(context).apply { title = "Chapter fetching" }
    screen.addPreference(category)

    val uploadSort = SwitchPreferenceCompat(context).apply {
        key = FetchPrefs.UPLOAD_SORT
        title = "Fetch newest uploads first"
        summary = "Request chapters ordered by upload date instead of chapter number, so new uploads " +
            "(including older chapter numbers) appear on the first page and a refresh can stop early."
        setDefaultValue(true)
    }
    val fastSkip = SwitchPreferenceCompat(context).apply {
        key = FetchPrefs.FAST_SKIP
        title = "Skip chapter fetch when nothing is new"
        summary = "Before refreshing a series, compare its latest upload time with the last fetch. " +
            "The site only gives \"3h ago\" style labels, so the label is shifted one unit newer " +
            "(amount minus one) to avoid missing a chapter. Only applies when a fetch has already " +
            "reached known chapters."
        setDefaultValue(true)
    }
    val batch = ListPreference(context).apply {
        key = FetchPrefs.BATCH
        title = "Chapters per request"
        entries = FetchPrefs.BATCH_CHOICES.map { if (it == FetchPrefs.DEFAULT_BATCH) "$it chapters (default)" else "$it chapters" }.toTypedArray()
        entryValues = FetchPrefs.BATCH_CHOICES.map { it.toString() }.toTypedArray()
        setDefaultValue(FetchPrefs.DEFAULT_BATCH.toString())
        summary = "%s. When refreshing a known series, a 20-chapter probe is tried first."
    }
    listOf(uploadSort, fastSkip, batch).forEach(category::addPreference)

    Preference(context).apply {
        title = "Randomized request spacing"
        summary = "Applies to chapter-list refreshes (not the first load with a site pass). A random " +
            "interval between the minimum and maximum is used. Defaults: 2.5–5 seconds. " +
            "Change one setting at a time when comparing."
        isSelectable = false
        isPersistent = false
    }.let(category::addPreference)

    fun gapList(key: String, title: String, choices: List<Long>, default: Long) = ListPreference(context).apply {
        this.key = key
        this.title = title
        entries = choices.map(::seconds).toTypedArray()
        entryValues = choices.map { it.toString() }.toTypedArray()
        setDefaultValue(default.toString())
        summary = "%s"
    }

    fun check(preference: Preference, value: Any?, minKey: String, maxKey: String, message: String): Boolean {
        val number = (value as? String)?.toLongOrNull() ?: return false
        val other = prefs.getString(if (preference.key == minKey) maxKey else minKey, null)?.toLongOrNull()
        val ok = other == null || if (preference.key == minKey) number <= other else number >= other
        if (!ok) Toast.makeText(context, message, Toast.LENGTH_LONG).show()
        return ok
    }

    val withinMin = gapList(FetchPrefs.GAP_MIN, "Minimum chapter-request gap", FetchPrefs.GAP_CHOICES, FetchPrefs.DEFAULT_GAP_MIN)
    val withinMax = gapList(FetchPrefs.GAP_MAX, "Maximum chapter-request gap", FetchPrefs.GAP_CHOICES, FetchPrefs.DEFAULT_GAP_MAX)
    val withinCheck = Preference.OnPreferenceChangeListener { p, v ->
        check(p, v, FetchPrefs.GAP_MIN, FetchPrefs.GAP_MAX, "The maximum gap can't be below the minimum. Change the other bound first.")
    }
    withinMin.onPreferenceChangeListener = withinCheck
    withinMax.onPreferenceChangeListener = withinCheck

    val separate = SwitchPreferenceCompat(context).apply {
        key = FetchPrefs.SEPARATE
        title = "Separate gaps between series"
        summary = "OFF: one shared timer for every chapter request. ON: keep the chapter-request gap " +
            "within each series and use the range below when switching series. 0–0 removes only " +
            "the between-series wait."
        setDefaultValue(false)
    }
    val betweenMin = gapList(FetchPrefs.SERIES_MIN, "Minimum gap between series", FetchPrefs.SERIES_CHOICES, FetchPrefs.DEFAULT_GAP_MIN)
    val betweenMax = gapList(FetchPrefs.SERIES_MAX, "Maximum gap between series", FetchPrefs.SERIES_CHOICES, FetchPrefs.DEFAULT_GAP_MAX)
    val betweenCheck = Preference.OnPreferenceChangeListener { p, v ->
        check(p, v, FetchPrefs.SERIES_MIN, FetchPrefs.SERIES_MAX, "The maximum between-series gap can't be below the minimum.")
    }
    betweenMin.onPreferenceChangeListener = betweenCheck
    betweenMax.onPreferenceChangeListener = betweenCheck

    val noFirstPage = SwitchPreferenceCompat(context).apply {
        key = FetchPrefs.NO_FIRST_PAGE
        title = "No first-page pacing (Experimental)"
        summary = "Skip the wait for the first page-one request of each chapter fetch, whichever sort " +
            "is used. Later pages keep normal pacing. Closely spaced requests may increase blocking."
        setDefaultValue(false)
    }
    val noFirstUpload = SwitchPreferenceCompat(context).apply {
        key = FetchPrefs.NO_FIRST_UPLOAD
        title = "Skip first upload-list wait (Experimental)"
        summary = "Let the first upload-sorted chapter request of each fetch ignore chapter and " +
            "between-series spacing. Following requests keep normal gaps."
        setDefaultValue(false)
    }

    listOf(withinMin, withinMax, separate, betweenMin, betweenMax, noFirstPage, noFirstUpload).forEach(category::addPreference)

    Preference(context).apply {
        title = "Restore working defaults"
        summary = "Upload sort and fast skip on, 100 chapters per request, shared timer, 2.5–5 seconds."
        isPersistent = false
        setOnPreferenceClickListener {
            prefs.edit()
                .putBoolean(FetchPrefs.UPLOAD_SORT, true)
                .putBoolean(FetchPrefs.FAST_SKIP, true)
                .putString(FetchPrefs.BATCH, FetchPrefs.DEFAULT_BATCH.toString())
                .putString(FetchPrefs.GAP_MIN, FetchPrefs.DEFAULT_GAP_MIN.toString())
                .putString(FetchPrefs.GAP_MAX, FetchPrefs.DEFAULT_GAP_MAX.toString())
                .putBoolean(FetchPrefs.SEPARATE, false)
                .putString(FetchPrefs.SERIES_MIN, FetchPrefs.DEFAULT_GAP_MIN.toString())
                .putString(FetchPrefs.SERIES_MAX, FetchPrefs.DEFAULT_GAP_MAX.toString())
                .putBoolean(FetchPrefs.NO_FIRST_PAGE, false)
                .putBoolean(FetchPrefs.NO_FIRST_UPLOAD, false)
                .apply()
            uploadSort.isChecked = true
            fastSkip.isChecked = true
            batch.value = FetchPrefs.DEFAULT_BATCH.toString()
            withinMin.value = FetchPrefs.DEFAULT_GAP_MIN.toString()
            withinMax.value = FetchPrefs.DEFAULT_GAP_MAX.toString()
            separate.isChecked = false
            betweenMin.value = FetchPrefs.DEFAULT_GAP_MIN.toString()
            betweenMax.value = FetchPrefs.DEFAULT_GAP_MAX.toString()
            noFirstPage.isChecked = false
            noFirstUpload.isChecked = false
            true
        }
    }.let(category::addPreference)
}
