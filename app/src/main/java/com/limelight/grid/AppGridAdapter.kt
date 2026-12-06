package com.limelight.grid

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.view.View
import android.widget.ImageView
import android.widget.TextView

import com.limelight.AppView
import com.limelight.R
import com.limelight.grid.assets.CachedAppAssetLoader
import com.limelight.grid.assets.DiskAssetLoader
import com.limelight.grid.assets.MemoryAssetLoader
import com.limelight.grid.assets.NetworkAssetLoader
import com.limelight.nvstream.http.ComputerDetails
import com.limelight.preferences.PreferenceConfiguration
import com.limelight.utils.AppIconCache

class AppGridAdapter(
    context: Context,
    prefs: PreferenceConfiguration,
    private val computer: ComputerDetails,
    private val uniqueId: String,
    private val showHiddenApps: Boolean
) : GenericGridAdapter<AppView.AppObject>(context, getLayoutIdForPreferences(prefs)) {

    private var loader: CachedAppAssetLoader? = null
    /** The remote terminal tile, always last and never hidden; null when the host has none. */
    private var terminalItem: AppView.AppObject? = null
    private var terminalPoster: Bitmap? = null

    fun setTerminalItem(item: AppView.AppObject?) {
        terminalItem?.let { itemList.remove(it) }
        terminalItem = item
        item?.let { itemList.add(it) }
    }

    private fun appendTerminalItem() {
        terminalItem?.let { if (it !in itemList) itemList.add(it) }
    }
    private var hiddenAppIds: MutableSet<Int> = HashSet()
    private val allApps = ArrayList<AppView.AppObject>()

    init {
        updateLayoutWithPreferences(context, prefs)
    }

    fun updateHiddenApps(newHiddenAppIds: Set<Int>, hideImmediately: Boolean) {
        hiddenAppIds.clear()
        hiddenAppIds.addAll(newHiddenAppIds)

        if (hideImmediately) {
            itemList.clear()
            for (app in allApps) {
                app.isHidden = app.app.appId in hiddenAppIds
                if (!app.isHidden || showHiddenApps) {
                    itemList.add(app)
                }
            }
            appendTerminalItem()
        } else {
            for (app in allApps) {
                app.isHidden = app.app.appId in hiddenAppIds
            }
        }

        notifyDataSetChanged()
    }

    fun updateLayoutWithPreferences(context: Context, prefs: PreferenceConfiguration) {
        val itemWidth = getItemWidthForPreferences(context, prefs)

        val scalingDivisor = (ART_WIDTH_PX.toDouble() / itemWidth).coerceAtLeast(1.0)

        if (loader != null) {
            cancelQueuedOperations()
        }

        loader = CachedAppAssetLoader(
            context,
            computer,
            scalingDivisor,
            NetworkAssetLoader(context, uniqueId),
            MemoryAssetLoader(),
            DiskAssetLoader(context),
            BitmapFactory.decodeResource(context.resources, R.drawable.no_app_image)
        )

        setLayoutId(getLayoutIdForPreferences(prefs))
    }

    fun cancelQueuedOperations() {
        loader?.cancelForegroundLoads()
        loader?.cancelBackgroundLoads()
        loader?.freeCacheMemory()
    }

    fun getLoader(): CachedAppAssetLoader? = loader

    fun addApp(app: AppView.AppObject) {
        app.isHidden = app.app.appId in hiddenAppIds
        allApps.add(app)

        if (showHiddenApps || !app.isHidden) {
            loader?.queueCacheLoad(app.app)
            val terminalIndex = terminalItem?.let { itemList.indexOf(it) } ?: -1
            if (terminalIndex >= 0) itemList.add(terminalIndex, app) else itemList.add(app)
        }
    }

    fun removeApp(app: AppView.AppObject) {
        itemList.remove(app)
        allApps.remove(app)
    }

    fun rebuildAppList(newApps: List<AppView.AppObject>) {
        allApps.clear()
        itemList.clear()

        for (app in newApps) {
            app.isHidden = app.app.appId in hiddenAppIds
            allApps.add(app)

            if (showHiddenApps || !app.isHidden) {
                loader?.queueCacheLoad(app.app)
                itemList.add(app)
            }
        }
        appendTerminalItem()
    }

    override fun clear() {
        super.clear()
        allApps.clear()
        appendTerminalItem()
    }

    override fun getItemId(i: Int): Long {
        return if (i in 0 until itemList.size) {
            itemList[i].app.appId.toLong()
        } else {
            super.getItemId(i)
        }
    }

    override fun populateView(
        parentView: View,
        imgView: ImageView?,
        spinnerView: View?,
        txtView: TextView?,
        overlayView: ImageView?,
        obj: AppView.AppObject
    ) {
        if (obj.isTerminal) {
            imgView?.setImageBitmap(terminalPoster ?: drawTerminalPoster().also { terminalPoster = it })
            imgView?.visibility = View.VISIBLE
            txtView?.text = obj.app.appName
            txtView?.visibility = View.VISIBLE
            overlayView?.visibility = View.GONE
            parentView.alpha = 1.0f
            return
        }
        loader?.populateImageView(obj, imgView!!, txtView, false) { bitmap ->
            AppIconCache.instance.putIcon(computer, obj.app, bitmap)
        }

        if (obj.isRunning) {
            overlayView?.setImageResource(R.drawable.ic_play_cute)
            overlayView?.visibility = View.VISIBLE
        } else {
            overlayView?.visibility = View.GONE
        }

        parentView.alpha = if (obj.isHidden) 0.40f else 1.0f
    }

    companion object {
        private const val ART_WIDTH_PX = 300

        /** Box art for the remote terminal tile: a prompt on a dark card. */
        private fun drawTerminalPoster(): Bitmap {
            val width = 300
            val height = 400
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            canvas.drawColor(0xFF15181D.toInt())
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = 0xFF7EE787.toInt()
                typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                textSize = 120f
                textAlign = Paint.Align.CENTER
            }
            val baseline = height / 2f - (paint.descent() + paint.ascent()) / 2f - 30f
            canvas.drawText(">_", width / 2f, baseline, paint)
            return bitmap
        }

        fun getItemWidthForPreferences(context: Context, prefs: PreferenceConfiguration): Int {
            val widthRes = if (prefs.smallIconMode) {
                R.dimen.appview_small_card_width
            } else {
                R.dimen.appview_large_card_width
            }
            return context.resources.getDimensionPixelSize(widthRes)
        }

        fun getLayoutIdForPreferences(prefs: PreferenceConfiguration): Int {
            return if (prefs.smallIconMode) R.layout.app_grid_item_small else R.layout.app_grid_item
        }

        private fun sortList(list: MutableList<AppView.AppObject>) {
            list.sortWith(Comparator.comparing { it.app.appName.lowercase() })
        }
    }
}
