package com.chakra.comicreader.ui.reader

import android.graphics.Bitmap
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.chakra.comicreader.ComicReaderApp
import com.chakra.comicreader.data.archive.ComicArchiveFactory
import com.chakra.comicreader.data.library.LibraryRepository
import com.chakra.comicreader.data.page.PageLoader
import com.chakra.comicreader.detection.Panel
import com.chakra.comicreader.detection.PanelSource
import com.chakra.comicreader.detection.ReaderViewport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.roundToInt

/**
 * Reading state machine for a single comic.
 *
 * Each page is read as a sequence of "slots": slot 0 is the whole page (zoomed-out intro), slots
 * `1..n` are the detected panels in reading order, and slot `n+1` is the whole page again (the
 * zoomed-out outro). Advancing past the outro turns to the next page (which starts at its intro),
 * so the view is always zoomed out across a page turn — matching the desired transition.
 *
 * Panels are detected lazily: the current page on demand, with the next page prefetched in the
 * background. Bitmaps are cached by [PageLoader]; ordered panels are cached here per page.
 */
class ReaderViewModel(
    private val comicId: Long,
    private val repository: LibraryRepository,
    private val panelSource: PanelSource,
) : ViewModel() {

    private val _state = MutableStateFlow(ReaderUiState())
    val state: StateFlow<ReaderUiState> = _state.asStateFlow()

    private var pageLoader: PageLoader? = null
    private val panelCache = HashMap<Int, List<Panel>>()

    private var rightToLeft = false
    /** The reader's drawing area, rounded to [VIEWPORT_STEP_DP]; panels are planned for it. */
    private var viewport: ReaderViewport? = null
    private var navJob: Job? = null
    private var prefetchJob: Job? = null
    private var progressJob: Job? = null

    init {
        viewModelScope.launch { open() }
    }

    private suspend fun open() {
        val comic = repository.getComic(comicId)
        if (comic == null) {
            _state.update { it.copy(loading = false, error = "Comic not found.") }
            return
        }
        rightToLeft = comic.rightToLeft
        // Opening parses the archive index (and loads the 7-Zip native lib for CBR): keep it off Main.
        val archive = try {
            withContext(Dispatchers.IO) { ComicArchiveFactory.open(File(comic.filePath)) }
        } catch (t: Throwable) {
            _state.update { it.copy(loading = false, error = "Could not open this comic: ${t.message}") }
            return
        }
        pageLoader = PageLoader(archive)
        _state.update {
            it.copy(
                title = comic.title,
                pageCount = archive.pageCount,
                rightToLeft = rightToLeft,
            )
        }
        goToPage(comic.lastPage.coerceIn(0, (archive.pageCount - 1).coerceAtLeast(0)), comic.lastSlot)
    }

    fun next() {
        val s = _state.value
        if (s.loading) return
        if (s.error != null) { // a page failed to load: step past it instead of dead-ending
            if (s.pageIndex < s.pageCount - 1) goToPage(s.pageIndex + 1, targetSlot = 0)
            return
        }
        apply(ReaderNavigation.next(s.slot, s.panels.size, s.pageIndex, s.pageCount))
    }

    fun previous() {
        val s = _state.value
        if (s.loading) return
        if (s.error != null) {
            if (s.pageIndex > 0) goToPage(s.pageIndex - 1, targetSlot = 0)
            return
        }
        apply(ReaderNavigation.previous(s.slot, s.pageIndex))
    }

    private fun apply(step: NavStep) {
        when (step.action) {
            NavAction.SLOT -> setSlot(step.slot)
            NavAction.PAGE -> goToPage(step.page, targetSlot = step.slot)
            NavAction.STAY -> Unit
        }
    }

    /** Turn to the next whole page (skips remaining panels), landing on its full-page view. */
    fun nextPage() {
        val s = _state.value
        if (s.loading) return
        if (s.pageIndex < s.pageCount - 1) goToPage(s.pageIndex + 1, targetSlot = 0)
    }

    /** Turn to the previous whole page, landing on its full-page view. */
    fun previousPage() {
        val s = _state.value
        if (s.loading) return
        if (s.pageIndex > 0) goToPage(s.pageIndex - 1, targetSlot = 0)
    }

    /** Zoom back out to the whole current page (full-page view). */
    fun showFullPage() {
        val s = _state.value
        if (s.loading || s.error != null) return
        if (s.slot != 0) setSlot(0)
    }

    /** Jump directly to a page (from the scrubber), landing on its full-page view. */
    fun jumpToPage(page: Int) {
        val s = _state.value
        if (s.pageCount == 0) return
        val target = page.coerceIn(0, s.pageCount - 1)
        if (target != s.pageIndex || s.error != null) goToPage(target, targetSlot = 0)
    }

    fun toggleReadingDirection() {
        rightToLeft = !rightToLeft
        panelCache.clear()
        _state.update { it.copy(rightToLeft = rightToLeft) }
        viewModelScope.launch { repository.setReadingDirection(comicId, rightToLeft) }
        // Re-detect current page with new ordering, keeping the page in view.
        goToPage(_state.value.pageIndex, targetSlot = 0)
    }

    /**
     * Tells the reader how big its drawing area is (dp), so wide panels are split only when the screen
     * needs it (issue #8). A real change (rotation, window resize) re-plans the page in view, keeping
     * the reader on the whole-page view so the new set of panels starts from the top.
     */
    fun setViewport(widthDp: Float, heightDp: Float) {
        if (widthDp <= 0f || heightDp <= 0f) return
        val next = ReaderViewport(
            (widthDp / VIEWPORT_STEP_DP).roundToInt() * VIEWPORT_STEP_DP,
            (heightDp / VIEWPORT_STEP_DP).roundToInt() * VIEWPORT_STEP_DP,
        )
        if (next == viewport) return
        val first = viewport == null
        viewport = next
        panelCache.clear()
        val s = _state.value
        // A page still loading re-plans itself (see panelsFor). A page already in view is re-planned
        // now: the first report keeps the resumed slot; a later change (rotation) goes to the whole page.
        if (s.page != null && s.error == null) goToPage(s.pageIndex, targetSlot = if (first) s.slot else 0)
    }

    private fun setSlot(slot: Int) {
        _state.update { it.copy(slot = slot) }
        persistProgress()
    }

    private fun goToPage(page: Int, targetSlot: Int) {
        val loader = pageLoader ?: return
        navJob?.cancel()
        prefetchJob?.cancel() // a stale prefetch must not queue behind the page the user wants now
        navJob = viewModelScope.launch {
            _state.update { it.copy(loading = it.page == null, detecting = true, error = null) }
            try {
                val bitmap = loader.loadPage(page)
                val panels = panelsFor(page, bitmap)
                val resolvedSlot = ReaderNavigation.resolveSlot(targetSlot, panels.size)
                _state.update {
                    it.copy(
                        loading = false,
                        detecting = false,
                        pageIndex = page,
                        page = bitmap,
                        panels = panels,
                        slot = resolvedSlot,
                        error = null,
                    )
                }
                persistProgress()
                prefetch(page + 1)
            } catch (e: CancellationException) {
                throw e // superseded by a newer navigation; not a load failure
            } catch (t: Throwable) {
                // Point at the failed page so next/previous/scrubber move on from it.
                _state.update {
                    it.copy(
                        loading = false, detecting = false, pageIndex = page,
                        error = "Failed to load page ${page + 1}: ${t.message}",
                    )
                }
            }
        }
    }

    private suspend fun panelsFor(page: Int, bitmap: Bitmap): List<Panel> {
        panelCache[page]?.let { return it }
        val rtl = rightToLeft
        var vp = viewport
        var detected = withContext(Dispatchers.Default) { panelSource.detect(bitmap, rtl, vp) }
        // The screen size can arrive (or change) while detecting: plan again for the current one.
        while (detected != null && vp != viewport) {
            vp = viewport
            detected = withContext(Dispatchers.Default) { panelSource.detect(bitmap, rtl, vp) }
        }
        detected ?: return listOf(Panel.FULL_PAGE) // detection failed: whole page now, retry next visit
        // The direction may have been toggled while detecting; don't cache stale-order panels.
        if (rtl == rightToLeft) panelCache[page] = detected
        return detected
    }

    private fun prefetch(page: Int) {
        val loader = pageLoader ?: return
        if (page < 0 || page >= _state.value.pageCount) return
        if (panelCache.containsKey(page)) return
        prefetchJob?.cancel()
        prefetchJob = viewModelScope.launch {
            runCatching {
                val bmp = loader.loadPage(page)
                panelsFor(page, bmp)
            }
        }
    }

    private fun persistProgress() {
        val s = _state.value
        // Chained so writes land in call order (Room dispatches suspend queries across threads).
        val previous = progressJob
        progressJob = viewModelScope.launch {
            previous?.join()
            repository.saveProgress(comicId, s.pageIndex, s.slot)
        }
    }

    override fun onCleared() {
        pageLoader?.close()
        pageLoader = null
    }

    companion object {
        /** Viewport sizes are rounded to this, so tiny inset changes don't re-plan the page. */
        private const val VIEWPORT_STEP_DP = 16f

        fun factory(app: ComicReaderApp, comicId: Long): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    ReaderViewModel(comicId, app.libraryRepository, app.panelSource) as T
            }
    }
}

/**
 * @property slot 0 = full-page intro, 1..panels.size = panels, panels.size + 1 = full-page outro.
 */
data class ReaderUiState(
    val title: String = "",
    val loading: Boolean = true,
    val detecting: Boolean = false,
    val pageIndex: Int = 0,
    val pageCount: Int = 0,
    val page: Bitmap? = null,
    val panels: List<Panel> = listOf(Panel.FULL_PAGE),
    val slot: Int = 0,
    val rightToLeft: Boolean = false,
    val error: String? = null,
) {
    /** The page region currently framed by the camera. Intro/outro slots frame the whole page. */
    val currentCamera: Panel
        get() = if (slot in 1..panels.size) panels[slot - 1] else Panel.FULL_PAGE

    val isFullPageView: Boolean get() = slot !in 1..panels.size

    /** 1-based panel number for display, or null when showing the whole page. */
    val panelLabel: Int? get() = if (slot in 1..panels.size) slot else null
}
