package com.drmohammed.antiporn.ui.notification

import android.content.Intent
import android.os.Bundle
import android.view.View
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.chip.Chip
import com.google.android.material.snackbar.Snackbar
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.ActivityNotificationCenterBinding
import com.drmohammed.antiporn.notification.manager.AppNotificationManager
import com.drmohammed.antiporn.notification.model.NotificationActionType
import com.drmohammed.antiporn.notification.model.NotificationCategory
import com.drmohammed.antiporn.notification.router.NotificationActionRouter
import com.drmohammed.antiporn.ui.common.ConfirmActionDialogFragment
import com.drmohammed.antiporn.ui.common.scrollChipIntoCenterIfInScrollView
import com.drmohammed.antiporn.ui.common.showSafely
import com.drmohammed.antiporn.ui.settings.NotificationSettingsActivity
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import org.koin.androidx.viewmodel.ext.android.viewModel

/**
 * Activity presenting the In-App Notification Center and Event History.
 * Supports category filtering, mark as read, batch clear, and deep-link routing.
 */
class NotificationCenterActivity : AppCompatActivity() {

    private lateinit var binding: ActivityNotificationCenterBinding
    private val viewModel: NotificationCenterViewModel by viewModel()
    private lateinit var adapter: NotificationAdapter
    private var lastItemClickTime = 0L
    private var lastActionClickTime = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityNotificationCenterBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applyWindowInsets()
        setupFragmentResultListeners()
        setupToolbar()
        setupFilters()
        setupRecyclerView()
        observeViewModel()
        handleIntentAction(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntentAction(intent)
    }

    private fun applyWindowInsets() {
        val appBarLeft = binding.appBarLayout.paddingLeft
        val appBarTop = binding.appBarLayout.paddingTop
        val appBarRight = binding.appBarLayout.paddingRight
        val appBarBottom = binding.appBarLayout.paddingBottom

        val rvLeft = binding.rvNotifications.paddingLeft
        val rvTop = binding.rvNotifications.paddingTop
        val rvRight = binding.rvNotifications.paddingRight
        val rvBottom = binding.rvNotifications.paddingBottom

        val emptyLeft = binding.layoutEmptyState.paddingLeft
        val emptyTop = binding.layoutEmptyState.paddingTop
        val emptyRight = binding.layoutEmptyState.paddingRight
        val emptyBottom = binding.layoutEmptyState.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(binding.layoutRootNotificationCenter) { _, windowInsets ->
            val insets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            binding.appBarLayout.setPadding(
                appBarLeft + insets.left,
                appBarTop + insets.top,
                appBarRight + insets.right,
                appBarBottom
            )
            binding.rvNotifications.setPadding(
                rvLeft + insets.left,
                rvTop,
                rvRight + insets.right,
                rvBottom + insets.bottom
            )
            binding.layoutEmptyState.setPadding(
                emptyLeft + insets.left,
                emptyTop,
                emptyRight + insets.right,
                emptyBottom + insets.bottom
            )
            windowInsets
        }
    }

    private fun handleIntentAction(intent: Intent?) {
        val notifId = intent?.getLongExtra(AppNotificationManager.EXTRA_NOTIFICATION_ID, -1L) ?: -1L
        if (notifId > 0L) {
            intent?.removeExtra(AppNotificationManager.EXTRA_NOTIFICATION_ID)
            viewModel.markAsRead(notifId)
        }
        val actionKey = intent?.getStringExtra(AppNotificationManager.EXTRA_ACTION_TYPE) ?: return
        val payload = intent.getStringExtra(AppNotificationManager.EXTRA_ACTION_PAYLOAD)
        val actionType = NotificationActionType.fromKey(actionKey)
        if (actionType != NotificationActionType.NONE) {
            intent.removeExtra(AppNotificationManager.EXTRA_ACTION_TYPE)
            intent.removeExtra(AppNotificationManager.EXTRA_ACTION_PAYLOAD)
            NotificationActionRouter.route(this, actionType, payload)
        }
    }

    private fun setupToolbar() {
        binding.toolbar.setNavigationOnClickListener {
            finish()
        }

        binding.toolbar.setOnMenuItemClickListener { item ->
            val now = android.os.SystemClock.elapsedRealtime()
            if (now - lastActionClickTime < 500L) return@setOnMenuItemClickListener true
            lastActionClickTime = now

            when (item.itemId) {
                R.id.action_notification_settings -> {
                    startActivity(Intent(this, NotificationSettingsActivity::class.java))
                    true
                }
                R.id.action_mark_all_read -> {
                    viewModel.markAllAsRead()
                    true
                }
                R.id.action_clear_all -> {
                    showClearConfirmationDialog()
                    true
                }
                else -> false
            }
        }
    }

    private fun setupFilters() {
        binding.chipGroupFilters.setOnCheckedStateChangeListener { _, checkedIds ->
            if (checkedIds.isEmpty()) return@setOnCheckedStateChangeListener
            val checkedId = checkedIds.first()
            binding.chipGroupFilters.findViewById<Chip>(checkedId)?.let {
                binding.chipGroupFilters.scrollChipIntoCenterIfInScrollView(it)
            }
            if (checkedId == R.id.chipFilterUnread) {
                viewModel.setFilter(category = null, unreadOnly = true)
                return@setOnCheckedStateChangeListener
            }

            val selectedCategory = when (checkedId) {
                R.id.chipFilterAnnouncements -> NotificationCategory.ANNOUNCEMENTS
                R.id.chipFilterApprovals -> NotificationCategory.APPROVALS
                R.id.chipFilterGuardian -> NotificationCategory.GUARDIAN
                R.id.chipFilterCurfew -> NotificationCategory.CURFEW
                R.id.chipFilterShields -> NotificationCategory.SHIELDS
                R.id.chipFilterAi -> NotificationCategory.AI
                R.id.chipFilterOta -> NotificationCategory.OTA
                R.id.chipFilterSystem -> NotificationCategory.SYSTEM
                else -> null
            }
            viewModel.setFilter(category = selectedCategory, unreadOnly = false)
        }
    }

    private fun setupRecyclerView() {
        adapter = NotificationAdapter { notification ->
            val now = android.os.SystemClock.elapsedRealtime()
            if (now - lastItemClickTime < 500L) return@NotificationAdapter
            lastItemClickTime = now

            if (!notification.isRead) {
                viewModel.markAsRead(notification.id)
            }
            NotificationActionRouter.route(this, notification)
        }

        binding.rvNotifications.layoutManager = LinearLayoutManager(this)
        binding.rvNotifications.adapter = adapter

        val swipeCallback = object : ItemTouchHelper.SimpleCallback(
            0,
            ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT
        ) {
            override fun getSwipeDirs(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder
            ): Int {
                return if (viewHolder.itemViewType == NotificationAdapter.VIEW_TYPE_ITEM) {
                    super.getSwipeDirs(recyclerView, viewHolder)
                } else {
                    0
                }
            }

            override fun onMove(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder
            ): Boolean = false

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {
                val position = viewHolder.bindingAdapterPosition
                if (position == RecyclerView.NO_POSITION) return
                val removed = adapter.getNotificationAt(position) ?: return
                viewModel.deleteNotification(removed.id) { deleted ->
                    if (isFinishing || isDestroyed) return@deleteNotification
                    if (deleted) {
                        Snackbar.make(
                            binding.layoutRootNotificationCenter,
                            R.string.notif_deleted_snackbar,
                            Snackbar.LENGTH_LONG
                        ).setAction(R.string.action_undo) {
                            viewModel.restoreNotification(removed)
                        }.show()
                    } else {
                        val restorePos = position.coerceIn(0, (adapter.itemCount - 1).coerceAtLeast(0))
                        if (adapter.itemCount > 0) {
                            adapter.notifyItemChanged(restorePos)
                        }
                    }
                }
            }
        }
        ItemTouchHelper(swipeCallback).attachToRecyclerView(binding.rvNotifications)

        binding.btnResetFilter.setOnClickListener {
            binding.chipFilterAll.isChecked = true
            viewModel.clearFilters()
        }
    }

    private fun observeViewModel() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.feedItems.collectLatest { feed ->
                        adapter.submitList(feed)
                        val isEmpty = feed.isEmpty()
                        binding.layoutEmptyState.visibility = if (isEmpty) View.VISIBLE else View.GONE
                        binding.rvNotifications.visibility = if (isEmpty) View.GONE else View.VISIBLE

                        if (isEmpty) {
                            val hasFilter = viewModel.selectedCategory.value != null || viewModel.unreadOnly.value
                            if (hasFilter) {
                                binding.tvEmptyTitle.setText(R.string.empty_filtered_notifications_title)
                                binding.tvEmptyDesc.setText(R.string.empty_filtered_notifications_desc)
                                binding.btnResetFilter.visibility = View.VISIBLE
                            } else {
                                binding.tvEmptyTitle.setText(R.string.empty_notifications_title)
                                binding.tvEmptyDesc.setText(R.string.empty_notifications_desc)
                                binding.btnResetFilter.visibility = View.GONE
                            }
                        }
                    }
                }

                launch {
                    viewModel.unreadCount.collectLatest { count ->
                        binding.toolbar.menu.findItem(R.id.action_mark_all_read)?.isEnabled = count > 0
                    }
                }

                launch {
                    combine(
                        viewModel.availableCategories,
                        viewModel.selectedCategory
                    ) { categories, selected -> categories to selected }
                        .collectLatest { (categories, selected) ->
                            binding.toolbar.menu.findItem(R.id.action_clear_all)?.isEnabled =
                                categories.isNotEmpty()
                            val chipMap = listOf(
                                binding.chipFilterAnnouncements to NotificationCategory.ANNOUNCEMENTS,
                                binding.chipFilterApprovals to NotificationCategory.APPROVALS,
                                binding.chipFilterGuardian to NotificationCategory.GUARDIAN,
                                binding.chipFilterCurfew to NotificationCategory.CURFEW,
                                binding.chipFilterShields to NotificationCategory.SHIELDS,
                                binding.chipFilterAi to NotificationCategory.AI,
                                binding.chipFilterOta to NotificationCategory.OTA,
                                binding.chipFilterSystem to NotificationCategory.SYSTEM
                            )
                            for ((chip, category) in chipMap) {
                                chip.visibility = if (categories.contains(category) || selected == category) {
                                    View.VISIBLE
                                } else {
                                    View.GONE
                                }
                            }
                        }
                }
            }
        }
    }

    private fun setupFragmentResultListeners() {
        supportFragmentManager.setFragmentResultListener(REQ_CLEAR_NOTIFICATIONS, this) { _, bundle ->
            if (bundle.getString(ConfirmActionDialogFragment.RESULT_BUTTON) == ConfirmActionDialogFragment.BUTTON_POSITIVE) {
                viewModel.clearAllNotifications()
            }
        }
    }

    private fun showClearConfirmationDialog() {
        if (isFinishing || isDestroyed) return
        supportFragmentManager.showSafely(TAG_CLEAR_NOTIFICATIONS) {
            ConfirmActionDialogFragment.newInstance(
                requestKey = REQ_CLEAR_NOTIFICATIONS,
                titleRes = R.string.confirm_clear_notifications_title,
                messageRes = R.string.confirm_clear_notifications_msg,
                positiveRes = R.string.btn_confirm_clear,
                negativeRes = android.R.string.cancel
            )
        }
    }

    companion object {
        private const val REQ_CLEAR_NOTIFICATIONS = "req_notif_clear_all"
        private const val TAG_CLEAR_NOTIFICATIONS = "tag_notif_clear_all"
    }
}
