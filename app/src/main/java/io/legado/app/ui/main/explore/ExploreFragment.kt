package io.legado.app.ui.main.explore

import android.os.Bundle
import android.view.View
import android.widget.PopupMenu
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SearchView
import androidx.core.view.isVisible
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import io.legado.app.R
import io.legado.app.base.VMBaseFragment
import io.legado.app.constant.AppLog
import io.legado.app.constant.PreferKey
import io.legado.app.data.AppDatabase
import io.legado.app.data.appDb
import io.legado.app.data.entities.BookSourcePart
import io.legado.app.data.entities.SearchBook
import io.legado.app.databinding.FragmentExploreBinding
import io.legado.app.help.source.clearExploreKindsCache
import io.legado.app.help.source.exploreKinds
import io.legado.app.lib.theme.primaryTextColor
import io.legado.app.lib.theme.accentColor
import io.legado.app.ui.book.explore.ExploreShowAdapter
import io.legado.app.ui.book.info.BookInfoActivity
import io.legado.app.ui.book.search.SearchActivity
import io.legado.app.ui.book.source.manage.BookSourceActivity
import io.legado.app.ui.login.SourceLoginActivity
import io.legado.app.ui.main.MainFragmentInterface
import io.legado.app.utils.applyTint
import io.legado.app.utils.applyStatusBarPadding
import io.legado.app.utils.flowWithLifecycleAndDatabaseChange
import io.legado.app.utils.getPrefString
import io.legado.app.utils.putPrefString
import io.legado.app.utils.startActivity
import io.legado.app.utils.toastOnUi
import io.legado.app.utils.viewbindingdelegate.viewBinding
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch

class ExploreFragment() : VMBaseFragment<ExploreViewModel>(R.layout.fragment_explore),
    MainFragmentInterface,
    ExploreShowAdapter.CallBack,
    ExploreFilterView.CallBack {

    constructor(position: Int) : this() {
        arguments = Bundle().apply { putInt("position", position) }
    }

    override val position: Int? get() = arguments?.getInt("position")
    override val viewModel by viewModels<ExploreViewModel>()

    private val binding by viewBinding(FragmentExploreBinding::bind)
    private val bookAdapter by lazy { ExploreShowAdapter(requireContext(), this) }
    private val searchView: SearchView by lazy { binding.searchView }
    private val filterView by lazy {
        ExploreFilterView(
            requireActivity() as AppCompatActivity,
            binding.filterRows,
            viewLifecycleOwner.lifecycleScope,
            this
        )
    }
    private val sources = arrayListOf<BookSourcePart>()
    private var selectedSource: BookSourcePart? = null
    private var sourceFlowJob: Job? = null
    private var categoryJob: Job? = null

    override fun onFragmentCreated(view: View, savedInstanceState: Bundle?) {
        binding.topBar.applyStatusBarPadding()
        initSearch()
        initBookList()
        binding.btnSourceFilter.setOnClickListener { showSourceMenu() }
        observeBooks()
        observeSources()
    }

    private fun initSearch() {
        searchView.applyTint(primaryTextColor)
        searchView.isSubmitButtonEnabled = true
        searchView.queryHint = getString(R.string.search_book_key)
        searchView.setOnQueryTextListener(object : SearchView.OnQueryTextListener {
            override fun onQueryTextSubmit(query: String?): Boolean {
                val key = query?.trim().orEmpty()
                if (key.isNotEmpty()) {
                    selectedSource?.let { SearchActivity.start(requireContext(), it, key) }
                        ?: SearchActivity.start(requireContext(), key)
                }
                searchView.clearFocus()
                return true
            }

            override fun onQueryTextChange(newText: String?): Boolean = false
        })
    }

    private fun initBookList() {
        binding.rvBooks.adapter = bookAdapter
        binding.rvBooks.itemAnimator = null
        binding.refreshLayout.setColorSchemeColors(accentColor)
        binding.refreshLayout.setOnRefreshListener {
            if (viewModel.hasCategorySelected) {
                viewModel.refreshCurrentCategory()
            } else {
                binding.refreshLayout.isRefreshing = false
            }
        }
        binding.rvBooks.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (dy <= 0) return
                val manager = recyclerView.layoutManager as? LinearLayoutManager ?: return
                if (manager.findLastVisibleItemPosition() >= bookAdapter.itemCount - 3) {
                    viewModel.loadNextPage()
                }
            }
        })
    }

    private fun observeBooks() {
        viewModel.booksState.observe(viewLifecycleOwner) { state ->
            bookAdapter.setItems(state.books)
            if (!state.isLoading) binding.refreshLayout.isRefreshing = false
            binding.progressLoading.isVisible = state.isLoading && state.books.isEmpty()
            binding.tvEmptyMsg.isVisible = !state.isLoading && state.books.isEmpty()
            binding.tvEmptyMsg.text = when {
                state.error != null -> getString(R.string.discovery_load_failed, state.error)
                viewModel.hasCategorySelected -> getString(R.string.discovery_no_books)
                else -> getString(R.string.discovery_choose_category)
            }
            if (state.error != null && state.books.isNotEmpty()) {
                toastOnUi(getString(R.string.discovery_load_failed, state.error))
            }
        }
        viewModel.upAdapterLiveData.observe(viewLifecycleOwner) {
            bookAdapter.notifyItemRangeChanged(0, bookAdapter.itemCount, Bundle().apply {
                putBoolean("isInBookshelf", true)
            })
        }
    }

    private fun observeSources() {
        sourceFlowJob?.cancel()
        sourceFlowJob = viewLifecycleOwner.lifecycleScope.launch {
            appDb.bookSourceDao.flowExplore()
                .flowWithLifecycleAndDatabaseChange(
                    viewLifecycleOwner.lifecycle,
                    Lifecycle.State.RESUMED,
                    AppDatabase.BOOK_SOURCE_TABLE_NAME
                )
                .catch { AppLog.put("发现页更新书源失败", it) }
                .conflate()
                .flowOn(IO)
                .collect { list ->
                    sources.clear()
                    sources.addAll(list)
                    val currentUrl = selectedSource?.bookSourceUrl
                        ?: requireContext().getPrefString(PreferKey.exploreSourceUrl)
                    val selected = list.firstOrNull { it.bookSourceUrl == currentUrl }
                        ?: list.firstOrNull()
                    if (selected == null) {
                        selectedSource = null
                        filterView.clear()
                    } else if (selected.bookSourceUrl != currentUrl || binding.filterRows.childCount == 0) {
                        selectSource(selected)
                    }
                }
        }
    }

    private fun selectSource(source: BookSourcePart, refresh: Boolean = false) {
        selectedSource = source
        requireContext().putPrefString(PreferKey.exploreSourceUrl, source.bookSourceUrl)
        searchView.queryHint = "${source.bookSourceName} · ${getString(R.string.search_book_key)}"
        viewModel.clearCategory()
        bookAdapter.setItems(emptyList())
        categoryJob?.cancel()
        categoryJob = viewLifecycleOwner.lifecycleScope.launch {
            runCatching {
                if (refresh) source.clearExploreKindsCache()
                source.getBookSource()?.let { it to source.exploreKinds() }
            }.onSuccess { data ->
                if (source.bookSourceUrl != selectedSource?.bookSourceUrl) return@onSuccess
                if (data == null) filterView.clear() else filterView.setData(data.first, data.second)
            }.onFailure {
                AppLog.put("发现页加载分类失败", it)
                toastOnUi(it.localizedMessage ?: it.javaClass.simpleName)
            }
        }
    }

    private fun showSourceMenu() {
        PopupMenu(requireContext(), binding.btnSourceFilter).apply {
            sources.forEachIndexed { index, source ->
                menu.add(1, index, index, source.bookSourceName).apply {
                    isCheckable = true
                    isChecked = source.bookSourceUrl == selectedSource?.bookSourceUrl
                }
            }
            var order = sources.size
            selectedSource?.takeIf { it.hasLoginUrl }?.let {
                menu.add(2, MENU_LOGIN, order++, getString(R.string.login))
            }
            menu.add(2, MENU_REFRESH, order++, getString(R.string.refresh))
            menu.add(2, MENU_MANAGE, order, getString(R.string.book_source))
            menu.setGroupCheckable(1, true, true)
            setOnMenuItemClickListener { item ->
                when {
                    item.groupId == 1 -> sources.getOrNull(item.itemId)?.let(::selectSource)
                    item.itemId == MENU_LOGIN -> selectedSource?.let {
                        startActivity<SourceLoginActivity> {
                            putExtra("type", "bookSource")
                            putExtra("key", it.bookSourceUrl)
                        }
                    }
                    item.itemId == MENU_REFRESH -> selectedSource?.let { selectSource(it, true) }
                    item.itemId == MENU_MANAGE -> startActivity<BookSourceActivity>()
                }
                true
            }
            show()
        }
    }

    override fun openExplore(title: String, url: String) {
        val source = selectedSource?.getBookSource() ?: return
        binding.rvBooks.scrollToPosition(0)
        viewModel.selectCategory(source, url)
    }

    override fun refreshExplore() {
        selectedSource?.let { selectSource(it, true) }
    }

    override fun isInBookshelf(book: SearchBook): Boolean = viewModel.isInBookShelf(book)

    override fun showBookInfo(book: SearchBook) {
        startActivity<BookInfoActivity> {
            putExtra("name", book.name)
            putExtra("author", book.author)
            putExtra("bookUrl", book.bookUrl)
        }
    }

    override fun onResume() {
        super.onResume()
        bookAdapter.upResumed(true)
    }

    override fun onPause() {
        filterView.saveState()
        bookAdapter.upResumed(false)
        searchView.clearFocus()
        super.onPause()
    }

    fun compressExplore() {
        if (binding.rvBooks.canScrollVertically(-1)) binding.rvBooks.smoothScrollToPosition(0)
        else binding.filterScroll.smoothScrollTo(0, 0)
    }

    companion object {
        private const val MENU_LOGIN = 10001
        private const val MENU_REFRESH = 10002
        private const val MENU_MANAGE = 10003
    }
}
