package dev.ii.tools.wear

import androidx.wear.protolayout.ActionBuilders
import androidx.wear.protolayout.ColorBuilders.argb
import androidx.wear.protolayout.DimensionBuilders.dp
import androidx.wear.protolayout.DimensionBuilders.expand
import androidx.wear.protolayout.DimensionBuilders.sp
import androidx.wear.protolayout.DimensionBuilders.wrap
import androidx.wear.protolayout.LayoutElementBuilders
import androidx.wear.protolayout.ModifiersBuilders
import androidx.wear.protolayout.ResourceBuilders
import androidx.wear.protolayout.TimelineBuilders
import androidx.wear.tiles.RequestBuilders
import androidx.wear.tiles.TileBuilders
import androidx.wear.tiles.TileService
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Wear OS ProtoLayout Tile matching native Wear OS Media Controls:
 * PC name & track title (tap opens WearMainActivity via launchAction),
 * Material Symbols Rounded Prev / Play-Pause / Next buttons, and Lock / Request unlock + Mute.
 */
class PcControlTileService : TileService() {
    companion object {
        private const val RESOURCES_VERSION = "3"
        private const val ID_PREV = "media_prev"
        private const val ID_PLAY_PAUSE = "media_play_pause"
        private const val ID_NEXT = "media_next"
        private const val ID_LOCK = "lock"
        private const val ID_UNLOCK = "request_unlock"
        private const val ID_WAKE = "wake"
        private const val ID_MUTE = "mute_toggle"

        private const val RES_PREV = "ic_prev"
        private const val RES_PLAY = "ic_play"
        private const val RES_PAUSE = "ic_pause"
        private const val RES_NEXT = "ic_next"
        private const val RES_LOCK = "ic_lock"
        private const val RES_UNLOCK = "ic_unlock"
        private const val RES_POWER = "ic_power"
        private const val RES_VOL_UP = "ic_vol_up"
        private const val RES_VOL_OFF = "ic_vol_off"
        private const val RES_MORE = "ic_more"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onTileRequest(requestParams: RequestBuilders.TileRequest): ListenableFuture<TileBuilders.Tile> {
        val future = SettableFuture.create<TileBuilders.Tile>()
        scope.launch {
            val clicked = requestParams.currentState.lastClickableId
            val cur = WatchClient.state.value
            if (clicked in setOf(ID_PREV, ID_PLAY_PAUSE, ID_NEXT, ID_LOCK, ID_UNLOCK, ID_WAKE, ID_MUTE)) {
                WatchClient.sendCommand(applicationContext, clicked, cur.pcId)
            } else if (cur.isExpired()) {
                WatchClient.requestState(applicationContext)
            }
            future.set(buildTile(WatchClient.state.value))
        }
        return future
    }

    override fun onTileResourcesRequest(requestParams: RequestBuilders.ResourcesRequest): ListenableFuture<ResourceBuilders.Resources> {
        val future = SettableFuture.create<ResourceBuilders.Resources>()
        val res = ResourceBuilders.Resources.Builder()
            .setVersion(RESOURCES_VERSION)
            .addIdToImageMapping(RES_PREV, androidRes(R.drawable.rounded_skip_previous_fill1))
            .addIdToImageMapping(RES_PLAY, androidRes(R.drawable.rounded_play_arrow_fill1))
            .addIdToImageMapping(RES_PAUSE, androidRes(R.drawable.rounded_pause_fill1))
            .addIdToImageMapping(RES_NEXT, androidRes(R.drawable.rounded_skip_next_fill1))
            .addIdToImageMapping(RES_LOCK, androidRes(R.drawable.rounded_lock))
            .addIdToImageMapping(RES_UNLOCK, androidRes(R.drawable.rounded_lock_open_right))
            .addIdToImageMapping(RES_POWER, androidRes(R.drawable.rounded_power_settings_new))
            .addIdToImageMapping(RES_VOL_UP, androidRes(R.drawable.rounded_volume_up))
            .addIdToImageMapping(RES_VOL_OFF, androidRes(R.drawable.rounded_volume_off))
            .addIdToImageMapping(RES_MORE, androidRes(R.drawable.rounded_more_vert))
            .build()
        future.set(res)
        return future
    }

    private fun androidRes(resId: Int): ResourceBuilders.ImageResource =
        ResourceBuilders.ImageResource.Builder()
            .setAndroidResourceByResId(
                ResourceBuilders.AndroidImageResourceByResId.Builder().setResourceId(resId).build(),
            )
            .build()

    private fun buildTile(s: WatchState): TileBuilders.Tile {
        val headline = when {
            !s.phoneConnected -> getString(R.string.status_phone_disconnected)
            !s.authorized -> getString(R.string.status_unauthorized)
            !s.online -> getString(R.string.status_pc_offline)
            s.locked -> getString(R.string.status_locked)
            s.mediaTitle.isBlank() -> getString(R.string.status_no_media)
            else -> s.mediaTitle
        }
        val pcLabel = s.pcName.ifBlank { getString(R.string.app_name) }

        val openAppAction = ActionBuilders.LaunchAction.Builder()
            .setAndroidActivity(
                ActionBuilders.AndroidActivity.Builder()
                    .setPackageName(packageName)
                    .setClassName(WearMainActivity::class.java.name)
                    .build(),
            )
            .build()

        val surfaceBg = 0xFF2B2C30.toInt()
        val accentBg = 0xFFA8C7FA.toInt()
        val accentFg = 0xFF062E6F.toInt()
        val white = 0xFFFFFFFF.toInt()

        val rootCol = LayoutElementBuilders.Column.Builder()
            .setWidth(expand())
            .setHeight(expand())
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .addContent(LayoutElementBuilders.Spacer.Builder().setHeight(dp(20f)).build())
            .addContent(
                LayoutElementBuilders.Box.Builder()
                    .setModifiers(
                        ModifiersBuilders.Modifiers.Builder()
                            .setClickable(
                                ModifiersBuilders.Clickable.Builder()
                                    .setId("open_details")
                                    .setOnClick(openAppAction)
                                    .build(),
                            )
                            .setPadding(ModifiersBuilders.Padding.Builder().setStart(dp(18f)).setEnd(dp(18f)).build())
                            .build(),
                    )
                    .addContent(
                        LayoutElementBuilders.Column.Builder()
                            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
                            .addContent(
                                LayoutElementBuilders.Text.Builder()
                                    .setText(pcLabel)
                                    .setMaxLines(1)
                                    .setFontStyle(
                                        LayoutElementBuilders.FontStyle.Builder()
                                            .setSize(sp(11f))
                                            .setColor(argb(0xFFA8C7FA.toInt()))
                                            .build(),
                                    )
                                    .build(),
                            )
                            .addContent(
                                LayoutElementBuilders.Text.Builder()
                                    .setText(headline)
                                    .setMaxLines(1)
                                    .setFontStyle(
                                        LayoutElementBuilders.FontStyle.Builder()
                                            .setSize(sp(15f))
                                            .setColor(argb(white))
                                            .build(),
                                    )
                                    .build(),
                            )
                            .build(),
                    )
                    .build(),
            )
            .addContent(LayoutElementBuilders.Spacer.Builder().setHeight(dp(10f)).build())

        // Center: Wake button when offline & wakeable, else Prev · Play/Pause · Next.
        if (!s.online && s.canWake) {
            rootCol.addContent(
                circleIconButton(
                    resId = RES_POWER,
                    id = ID_WAKE,
                    sizeDp = 62f,
                    iconDp = 30f,
                    bgColor = accentBg,
                    tintColor = accentFg,
                ),
            )
        } else {
            rootCol.addContent(
                LayoutElementBuilders.Row.Builder()
                    .setWidth(wrap())
                    .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
                    .addContent(circleIconButton(RES_PREV, ID_PREV, 44f, 22f, surfaceBg, white))
                    .addContent(LayoutElementBuilders.Spacer.Builder().setWidth(dp(10f)).build())
                    .addContent(
                        circleIconButton(
                            resId = if (s.playing) RES_PAUSE else RES_PLAY,
                            id = ID_PLAY_PAUSE,
                            sizeDp = 58f,
                            iconDp = 28f,
                            bgColor = if (s.playing) accentBg else surfaceBg,
                            tintColor = if (s.playing) accentFg else white,
                            radiusDp = if (s.playing) 18f else 29f,
                        ),
                    )
                    .addContent(LayoutElementBuilders.Spacer.Builder().setWidth(dp(10f)).build())
                    .addContent(circleIconButton(RES_NEXT, ID_NEXT, 44f, 22f, surfaceBg, white))
                    .build(),
            )
        }

        rootCol.addContent(LayoutElementBuilders.Spacer.Builder().setHeight(dp(10f)).build())

        // Bottom row: Mute · Lock/Unlock · More (opens detail screen)
        val lockId = if (s.locked) ID_UNLOCK else ID_LOCK
        val lockRes = if (s.locked) RES_UNLOCK else RES_LOCK
        val lockBg = if (s.locked) accentBg else surfaceBg
        val lockFg = if (s.locked) accentFg else white

        rootCol.addContent(
            LayoutElementBuilders.Row.Builder()
                .setWidth(wrap())
                .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
                .addContent(
                    pillIconButton(
                        resId = if (s.muted) RES_VOL_OFF else RES_VOL_UP,
                        id = ID_MUTE,
                        bgColor = if (s.muted) 0xFF8C1D18.toInt() else surfaceBg,
                        tintColor = white,
                        action = ActionBuilders.LoadAction.Builder().build(),
                    ),
                )
                .addContent(LayoutElementBuilders.Spacer.Builder().setWidth(dp(8f)).build())
                .addContent(
                    pillIconButton(
                        resId = lockRes,
                        id = lockId,
                        bgColor = lockBg,
                        tintColor = lockFg,
                        action = ActionBuilders.LoadAction.Builder().build(),
                    ),
                )
                .addContent(LayoutElementBuilders.Spacer.Builder().setWidth(dp(8f)).build())
                .addContent(
                    pillIconButton(
                        resId = RES_MORE,
                        id = "open_more",
                        bgColor = surfaceBg,
                        tintColor = white,
                        action = openAppAction,
                    ),
                )
                .build(),
        )

        val layout = LayoutElementBuilders.Layout.Builder().setRoot(rootCol.build()).build()
        val timeline = TimelineBuilders.Timeline.Builder()
            .addTimelineEntry(TimelineBuilders.TimelineEntry.Builder().setLayout(layout).build())
            .build()

        return TileBuilders.Tile.Builder()
            .setResourcesVersion(RESOURCES_VERSION)
            .setFreshnessIntervalMillis(60_000L)
            .setTileTimeline(timeline)
            .build()
    }

    private fun circleIconButton(
        resId: String,
        id: String,
        sizeDp: Float,
        iconDp: Float,
        bgColor: Int,
        tintColor: Int,
        radiusDp: Float = sizeDp / 2f,
    ): LayoutElementBuilders.LayoutElement =
        LayoutElementBuilders.Box.Builder()
            .setWidth(dp(sizeDp))
            .setHeight(dp(sizeDp))
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .setModifiers(
                ModifiersBuilders.Modifiers.Builder()
                    .setBackground(
                        ModifiersBuilders.Background.Builder()
                            .setColor(argb(bgColor))
                            .setCorner(ModifiersBuilders.Corner.Builder().setRadius(dp(radiusDp)).build())
                            .build(),
                    )
                    .setClickable(
                        ModifiersBuilders.Clickable.Builder()
                            .setId(id)
                            .setOnClick(ActionBuilders.LoadAction.Builder().build())
                            .build(),
                    )
                    .build(),
            )
            .addContent(
                LayoutElementBuilders.Image.Builder()
                    .setResourceId(resId)
                    .setWidth(dp(iconDp))
                    .setHeight(dp(iconDp))
                    .setColorFilter(
                        LayoutElementBuilders.ColorFilter.Builder().setTint(argb(tintColor)).build(),
                    )
                    .build(),
            )
            .build()

    private fun pillIconButton(
        resId: String,
        id: String,
        bgColor: Int,
        tintColor: Int,
        action: ActionBuilders.Action,
    ): LayoutElementBuilders.LayoutElement =
        LayoutElementBuilders.Box.Builder()
            .setWidth(dp(44f))
            .setHeight(dp(32f))
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .setModifiers(
                ModifiersBuilders.Modifiers.Builder()
                    .setBackground(
                        ModifiersBuilders.Background.Builder()
                            .setColor(argb(bgColor))
                            .setCorner(ModifiersBuilders.Corner.Builder().setRadius(dp(16f)).build())
                            .build(),
                    )
                    .setClickable(
                        ModifiersBuilders.Clickable.Builder()
                            .setId(id)
                            .setOnClick(action)
                            .build(),
                    )
                    .build(),
            )
            .addContent(
                LayoutElementBuilders.Image.Builder()
                    .setResourceId(resId)
                    .setWidth(dp(18f))
                    .setHeight(dp(18f))
                    .setColorFilter(
                        LayoutElementBuilders.ColorFilter.Builder().setTint(argb(tintColor)).build(),
                    )
                    .build(),
            )
            .build()
}
