package com.example.ja

import android.app.Activity
import android.view.ViewGroup
import android.os.SystemClock
import android.util.Log
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.focusable
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.Image
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.Canvas
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.key.onPreviewKeyEvent
import android.view.KeyEvent
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.Timeline
import androidx.media3.exoplayer.hls.HlsManifest
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.DecoderCounters
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.common.VideoSize
import androidx.media3.ui.PlayerView
import coil.compose.AsyncImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

@Stable
internal class JaLiveTvState(context:android.content.Context,val repository:JaLiveTvRepository,private val scope:CoroutineScope) {
    private val appContext=context.applicationContext
    private val defaultEpgOffsetMinutes = -480
    private val prefs=context.getSharedPreferences("ja_live_favorites",android.content.Context.MODE_PRIVATE)
    private val epgRelayStore=JaEpgRelayStore(context)
    var epgRelayConfigured by mutableStateOf(!epgRelayStore.read().isNullOrBlank())
    var epgRelayEnabled by mutableStateOf(epgRelayConfigured && epgRelayStore.isEnabled())
    private val epgSources=mutableStateMapOf<String,String>().apply {
        prefs.all.filterKeys{it.startsWith("epg-source:")}.forEach{(key,value)->(value as? String)?.takeIf{it.isNotBlank()}?.let{put(key.removePrefix("epg-source:"),it)}}
    }
    val epgOffsets=mutableStateMapOf<String,Int>().apply {
        prefs.all.filterKeys{it.startsWith("epg-offset:")}.forEach{(key,value)->(value as? Number)?.toInt()?.let{put(key.removePrefix("epg-offset:"),it.coerceIn(-720,720))}}
    }
    private val defaultGuideOverride="@ja-default-guide"
    private fun channelSourceKey(channel:JaLiveChannel)="channel:${channel.id}"
    private fun channelOffsetKey(channel:JaLiveChannel)="channel:${channel.id}"
    private fun guideSourceKey(channel:JaLiveChannel):String =
        listOf("source-iptv-org","source-daddylive","source-ntv").firstOrNull{it in channel.categories}
            ?.let { "source:$it" }.orEmpty()
    fun sourceLabel(channel:JaLiveChannel):String = when(guideSourceKey(channel)) {
        "source:source-iptv-org" -> "iptv-org.com"
        "source:source-daddylive" -> "DaddyLive TV"
        "source:source-ntv" -> "NTV"
        else -> "this source"
    }
    private fun sourceSettingKey(channel:JaLiveChannel):String = guideSourceKey(channel)
    fun guideSourceForScope(channel:JaLiveChannel,sourceScope:Boolean):String {
        if(sourceScope)return epgSources[sourceSettingKey(channel)].orEmpty()
        val key=channelSourceKey(channel)
        val local=epgSources[key]?:epgSources[channel.id]
        return when(local){defaultGuideOverride->"";null->epgSources[sourceSettingKey(channel)].orEmpty();else->local}
    }
    fun offsetForScope(channel:JaLiveChannel,sourceScope:Boolean):Int {
        if(sourceScope)return epgOffsets[sourceSettingKey(channel)]?:defaultEpgOffsetMinutes
        return epgOffsets[channelOffsetKey(channel)]?:epgOffsets[channel.id]?:epgOffsets[sourceSettingKey(channel)]?:defaultEpgOffsetMinutes
    }
    fun guideSources(channels:List<JaLiveChannel> = this.channels):Map<String,String> {
        val relayUrl=epgRelayStore.read().takeIf { epgRelayEnabled && epgRelayStore.isEnabled() }
        return channels.mapNotNull { channel ->
            val key=channelSourceKey(channel)
            val local=epgSources[key]?:epgSources[channel.id]
            val url=when {
                local==defaultGuideOverride -> null
                local!=null -> local
                relayUrl!=null -> relayUrl
                else -> epgSources[sourceSettingKey(channel)]
            }
            url?.takeIf{it.isNotBlank()}?.let{channel.id to it}
        }.toMap()
    }
    fun updateEpgRelayUrl(value:String):Boolean=runCatching{
        epgRelayStore.save(value)
        epgRelayStore.setEnabled(true)
        epgRelayConfigured=true
        epgRelayEnabled=true
        JaEpgRelayRefreshWorker.schedule(appContext)
        reloadGuide()
    }.isSuccess
    fun clearEpgRelayUrl():Boolean=runCatching{
        epgRelayStore.clear()
        epgRelayConfigured=false
        epgRelayEnabled=false
        JaEpgRelayRefreshWorker.cancel(appContext)
        reloadGuide()
    }.isSuccess
    fun setEpgRelayEnabled(enabled:Boolean):Boolean=runCatching{
        require(!enabled || epgRelayConfigured) { "Save a personal feed link before enabling EPG Relay." }
        epgRelayStore.setEnabled(enabled)
        epgRelayEnabled=enabled
        if(enabled)JaEpgRelayRefreshWorker.schedule(appContext) else JaEpgRelayRefreshWorker.cancel(appContext)
        reloadGuide()
    }.isSuccess
    fun epgOffset(channel:JaLiveChannel):Int = offsetForScope(channel,false)
    private fun supportedGuideUrl(value:String)=runCatching{
        val uri=java.net.URI(value);val host=uri.host?.lowercase(Locale.ROOT).orEmpty()
        uri.scheme.equals("https",true)&&uri.userInfo==null&&(host=="iptv-epg.org"||host.endsWith(".iptv-epg.org"))
    }.getOrDefault(false)
    fun updateEpgSettings(channel:JaLiveChannel,sourceScope:Boolean,sourceUrl:String,offsetMinutes:Int){
        val settingKey=if(sourceScope)sourceSettingKey(channel) else channelSourceKey(channel)
        if(settingKey.isBlank())return
        val source=sourceUrl.trim().takeIf{it.isBlank()||supportedGuideUrl(it)}.orEmpty()
        val storedSource=if(source.isBlank()&&!sourceScope)defaultGuideOverride else source
        if(storedSource.isBlank()){epgSources.remove(settingKey);prefs.edit().remove("epg-source:$settingKey").apply()}
        else {epgSources[settingKey]=storedSource;prefs.edit().putString("epg-source:$settingKey",storedSource).apply()}
        val offset=offsetMinutes.coerceIn(-720,720)
        if(sourceScope&&offset==defaultEpgOffsetMinutes){
            epgOffsets.remove(settingKey);prefs.edit().remove("epg-offset:$settingKey").apply()
        } else if(!sourceScope&&offset==(epgOffsets[sourceSettingKey(channel)]?:defaultEpgOffsetMinutes)) {
            val channelKey=channelOffsetKey(channel)
            epgOffsets.remove(channelKey);prefs.edit().remove("epg-offset:$channelKey").apply()
        } else {
            val offsetKey=if(sourceScope)settingKey else channelOffsetKey(channel)
            epgOffsets[offsetKey]=offset;prefs.edit().putInt("epg-offset:$offsetKey",offset).apply()
        }
        reloadGuide()
    }
    fun resetChannelEpgSettings(channel:JaLiveChannel){
        val scopedKey=channelSourceKey(channel)
        epgSources.remove(scopedKey);epgOffsets.remove(scopedKey)
        epgSources.remove(channel.id);epgOffsets.remove(channel.id)
        prefs.edit().remove("epg-source:$scopedKey").remove("epg-offset:$scopedKey")
            .remove("epg-source:${channel.id}").remove("epg-offset:${channel.id}").apply()
        reloadGuide()
    }
    val pinStore=JaIptvPinStore(context)
    var favorites by mutableStateOf(prefs.getStringSet("ids",emptySet())?.toSet()?:emptySet())
    var favoriteOrder by mutableStateOf(runCatching {
        val a=org.json.JSONArray(prefs.getString("order","[]"));(0 until a.length()).map{a.getString(it)}
    }.getOrDefault(emptyList()))
    private val moveSession=JaLiveTvMoveSession()
    private val groupOrders=mutableStateMapOf<String,List<String>>()
    private val sourceGroupOrders=mutableStateMapOf<String,List<String>>()
    var movingId by mutableStateOf<String?>(null)
    var draftOrder by mutableStateOf<List<String>>(emptyList())
    private var movingGroup=""
    var movingGroupId by mutableStateOf<String?>(null)
    var draftGroupOrder by mutableStateOf<List<String>>(emptyList())
    private var movingGroupSource=""
    var suppressPickUpRelease=false
    var sidebarOpen by mutableStateOf(true)
    var focusedChannel:String?=null
    val mainFocus=FocusRequester()
    val previewFocus=FocusRequester()
    var previewRequest by mutableIntStateOf(0)
    fun focusPreview(){previewRequest++}
    val groupFocus=FocusRequester()
    val groupList=LazyListState()
    val sourceFocus=FocusRequester()
    val sourceList=LazyListState()
    var source by mutableStateOf("Favorites")
    var adultGroupEnabled by mutableStateOf(pinStore.isAdultGroupEnabled())
    fun enableAdultOnlyGroup(){pinStore.enableAdultGroup();adultGroupEnabled=true}
    var previewChannel by mutableStateOf<JaLiveChannel?>(null)
    var playingChannelId by mutableStateOf<String?>(null)
    var timelineScale=0f
    var playerAttached by mutableStateOf(false)
    var fullscreen by mutableStateOf(false)
    var lastChannelId by mutableStateOf(prefs.getString("last-channel",null))
    init {
        JaEpgRelayRefreshWorker.schedule(appContext)
        if(!prefs.getBoolean("weather-channel-added",false)){
            favorites=favorites+JA_WEATHER_CHANNEL;favoriteOrder=listOf(JA_WEATHER_CHANNEL)+favoriteOrder.filter{it!=JA_WEATHER_CHANNEL}
            prefs.edit().putStringSet("ids",favorites).putString("order",org.json.JSONArray(favoriteOrder).toString())
                .putString("group-order:All Favorites",org.json.JSONArray(favoriteOrder).toString()).putBoolean("weather-channel-added",true).apply()
        }
        JaLiveTvRules.views().forEach{group->
            val stored=runCatching { val a=org.json.JSONArray(prefs.getString("group-order:$group","[]"));(0 until a.length()).map{a.getString(it)} }.getOrDefault(emptyList())
            val legacy=if(group=="All Favorites")runCatching{val a=org.json.JSONArray(prefs.getString("group-order:Favorites","[]"));(0 until a.length()).map{a.getString(it)}}.getOrDefault(emptyList()) else emptyList()
            groupOrders[group]=if(group=="All Favorites"&&stored.isEmpty())favoriteOrder.ifEmpty{legacy} else stored
        }
        val legacyBaseballOrder=prefs.getString("group-order:Baseball USA",null)
        if(!legacyBaseballOrder.isNullOrBlank()&&prefs.getString("group-order:Baseball","[]")=="[]"){
            prefs.edit().putString("group-order:Baseball",legacyBaseballOrder).remove("group-order:Baseball USA").apply()
        }
    }
    fun order(group:String,available:List<String>):List<String> {
        val stored=groupOrders.getOrPut(group){runCatching{val a=org.json.JSONArray(prefs.getString("group-order:$group","[]"));
            (0 until a.length()).map{a.getString(it)}}.getOrDefault(emptyList())}
        return JaLiveTvMoveSession.displayed(if(movingId!=null&&movingGroup==group)draftOrder else stored,available)
    }
    private fun sourceGroupOrder(source:String):List<String> = sourceGroupOrders.getOrPut(source){runCatching{
        val a=org.json.JSONArray(prefs.getString("source-group-order:$source","[]"))
        val stored=(0 until a.length()).map{a.getString(it)}
        val migrated=if(source=="NTV")stored.mapNotNull{group->when(group){
            "NFL USA","NTV NFL USA","Basketball USA","NTV Basketball USA"->null
            "Baseball USA"->"Baseball"
            else->group
        }}.distinct() else stored
        if(migrated!=stored)prefs.edit().putString("source-group-order:$source",org.json.JSONArray(migrated).toString()).apply()
        migrated
    }.getOrDefault(emptyList())}
    fun beginGroupMove(id:String,visible:List<String>){
        if(movingGroupId!=null||id !in visible)return
        movingGroupId=id;draftGroupOrder=visible.toList();movingGroupSource=source
    }
    fun moveGroup(direction:Int){
        val id=movingGroupId?:return
        draftGroupOrder=JaLiveTvOrder.move(draftGroupOrder,id,direction)
    }
    fun finishGroupMove(save:Boolean){
        val id=movingGroupId?:return
        val source=movingGroupSource
        if(save){
            val available=catalogIndex.groupsBySource[source].orEmpty()
            val merged=JaLiveTvMoveSession.merge(sourceGroupOrder(source),available,draftGroupOrder)
            sourceGroupOrders[source]=merged
            prefs.edit().putString("source-group-order:$source",org.json.JSONArray(merged).toString()).apply()
        }
        movingGroupId=null;draftGroupOrder=emptyList();movingGroupSource=""
        if(id in sourceGroups)scope.launch{groupList.scrollToItem(sourceGroups.indexOf(id).coerceAtLeast(0))}
    }
    fun beginMove(id:String,visible:List<String>,remote:Boolean){
        if(movingId!=null)return
        moveSession.begin(visible,id)
        movingId=moveSession.channel();draftOrder=moveSession.order();movingGroup=view;suppressPickUpRelease=remote
        returnChannel=id
    }
    fun moveChannel(direction:Int){
        moveSession.move(direction);draftOrder=moveSession.order();returnChannel=movingId
    }
    fun finishMove(save:Boolean){
        if(movingId==null)return
        val id=movingId
        if(save){
            val available=channels.filter{JaLiveTvRules.categoryMatches(movingGroup,it.categories)&&(movingGroup!="All Favorites"||it.id in favorites)}.map{it.id}
            val merged=JaLiveTvMoveSession.merge(groupOrders[movingGroup].orEmpty(),available,draftOrder)
            groupOrders[movingGroup]=merged
            val edit=prefs.edit().putString("group-order:$movingGroup",org.json.JSONArray(merged).toString())
            if(movingGroup=="All Favorites"){favoriteOrder=merged;edit.putString("order",org.json.JSONArray(merged).toString())}
            edit.apply()
        }
        moveSession.clear();movingId=null;draftOrder=emptyList();suppressPickUpRelease=false;returnChannel=id
    }
    fun stopPlayback(){
        adultOnlyUnlocked=false
        fullscreen=false
        previewChannel=null
        playingChannelId=null
        focusedChannel=null
        returnChannel=null
    }
    fun playbackStarted(channel:JaLiveChannel){
        playingChannelId=channel.id
        if(lastChannelId!=channel.id){lastChannelId=channel.id;prefs.edit().putString("last-channel",channel.id).apply()}
    }
    fun lockAdultOnly(){
        adultOnlyUnlocked=false
        if(previewChannel?.categories?.contains("ntv-adult-only")==true)stopPlayback()
    }
    fun tune(channel:JaLiveChannel,full:Boolean){
        val changedChannel=previewChannel?.id!=channel.id
        finishMove(false)
        if(changedChannel){playingChannelId=null;playerAttached=false}
        previewChannel=channel;fullscreen=full;focusedChannel=channel.id
        // Keep focus anchored to the selected channel while its preview player is created.
        if(!full)returnChannel=channel.id
        if(lastChannelId!=channel.id){lastChannelId=channel.id;prefs.edit().putString("last-channel",channel.id).apply()}
    }
    var appliedView:String?=null
    var view by mutableStateOf("All Favorites")
    var adultOnlyUnlocked by mutableStateOf(false)
    private data class CatalogIndex(
        val channels: List<JaLiveChannel>,
        val groupsBySource: Map<String,List<String>>,
        val channelsBySourceGroup: Map<Pair<String,String>,List<JaLiveChannel>>
    )
    private var catalogIndex by mutableStateOf(
        CatalogIndex(listOf(jaWeatherChannel()),emptyMap(),emptyMap())
    )
    val channels get() = catalogIndex.channels
    val sourceGroups get() = JaLiveTvMoveSession.displayed(
        if(movingGroupId!=null&&movingGroupSource==source)draftGroupOrder else sourceGroupOrder(source),
        catalogIndex.groupsBySource[source].orEmpty())
    val channelsBySourceGroup get() = catalogIndex.channelsBySourceGroup
    var catalogReady by mutableStateOf(false)
    var guide by mutableStateOf<JaLiveGuide?>(null)
    var loading by mutableStateOf(false)
    var guideLoading by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    var guideError by mutableStateOf<String?>(null)
    var saved by mutableStateOf(false)
    var verifiedAt by mutableStateOf("")
    var query by mutableStateOf("")
    var returnChannel by mutableStateOf<String?>(null)
    private var refreshJob:Job?=null
    private var lastAttempt=0L
    val list=LazyListState()
    val groups=androidx.compose.foundation.ScrollState(0)
    val timeline=androidx.compose.foundation.ScrollState(0)
    private fun saveOrder(changedId:String?=null){
        val edit=prefs.edit().putStringSet("ids",favorites.toSet()).putString("order",org.json.JSONArray(favoriteOrder).toString())
        if(changedId!=null){
            val changes=JaIptvFavoriteChanges.decode(prefs.getString("favorite-events",null)).toMutableMap()
            val timestamp=maxOf(System.currentTimeMillis(),(changes[changedId]?.updatedAt?:0L)+1)
            changes[changedId]=JaIptvFavoriteChanges.Change(changedId in favorites,timestamp)
            edit.putString("favorite-events",JaIptvFavoriteChanges.encode(changes))
        }
        edit.apply()
    }
    fun reloadPersonalFavorites(){
        favorites=prefs.getStringSet("ids",emptySet())?.toSet()?:emptySet()
        favoriteOrder=runCatching{val a=org.json.JSONArray(prefs.getString("order","[]"));(0 until a.length()).map{a.getString(it)}}.getOrDefault(emptyList())
        groupOrders.clear();sourceGroupOrders.clear()
        JaLiveTvRules.views().forEach{group->
            val saved=runCatching{val a=org.json.JSONArray(prefs.getString("group-order:$group","[]"));(0 until a.length()).map{a.getString(it)}}.getOrDefault(emptyList())
            val legacy=if(group=="All Favorites")runCatching{val a=org.json.JSONArray(prefs.getString("group-order:Favorites","[]"));(0 until a.length()).map{a.getString(it)}}.getOrDefault(emptyList()) else emptyList()
            groupOrders[group]=if(group=="All Favorites"&&saved.isEmpty())favoriteOrder.ifEmpty{legacy} else saved
        }
    }
    fun setFavorite(id:String, selected:Boolean){
        if ((id in favorites)==selected) return
        favorites=if(selected)favorites+id else favorites-id
        // Cancel an in-progress favorite reorder before changing membership.
        if(movingGroup=="All Favorites" && movingId!=null) finishMove(false)
        favoriteOrder=JaLiveTvOrder.reconcile(favoriteOrder,favorites,channels.map{it.id})
        groupOrders["All Favorites"]=favoriteOrder
        prefs.edit().putString("group-order:All Favorites",org.json.JSONArray(favoriteOrder).toString()).apply()
        saveOrder(id)
    }
    fun refresh(force:Boolean=false){
        if(refreshJob?.isActive==true)return
        val now=SystemClock.elapsedRealtime()
        if(!force&&catalogReady&&channels.isNotEmpty()&&now-lastAttempt<60_000)return
        lastAttempt=now
        // Owned by StreamingApp's scope, so opening a channel does not cancel the EPG download.
        refreshJob=scope.launch {
            loading=true;error=null
            try{
                var indexedChannels: List<JaLiveChannel>? = null
                suspend fun applyCatalog(result:JaLiveChannels){
                    if (indexedChannels !== result.channels) {
                        val indexStart = SystemClock.elapsedRealtime()
                        catalogIndex = withContext(Dispatchers.Default) {
                            val channels = listOf(jaWeatherChannel()) + result.channels.filter { it.id != JA_WEATHER_CHANNEL }
                            val allSourceGroups=JaLiveTvRules.sources().associateWith{sourceName->
                                val sourceChannels=channels.filter{JaLiveTvRules.sourceMatches(sourceName,it.categories)}
                                JaLiveTvRules.groupsForSource(sourceName,sourceChannels.flatMap{it.categories}.toSet())
                            }
                            val channelGroups=allSourceGroups.flatMap{(sourceName,sourceViews)->sourceViews.map{sourceName to it}}
                            val sourceIndex=channelGroups.associateWith{(sourceName,group)->channels.filter{channel->
                                JaLiveTvRules.sourceMatches(sourceName,channel.categories)&&
                                    (sourceName=="Favorites"&&group=="All Favorites"||
                                        sourceName!="Favorites"&&(group=="With EPG"||JaLiveTvRules.categoryMatches(group,channel.categories)))
                            }}
                            val sourceGroups=allSourceGroups.mapValues{(sourceName,sourceViews)->sourceViews.filter{group->
                                (sourceName=="Favorites"&&group=="All Favorites")||sourceIndex[sourceName to group].orEmpty().isNotEmpty()
                            }}
                            CatalogIndex(channels,sourceGroups,sourceIndex)
                        }
                        indexedChannels = result.channels
                        android.util.Log.i("JA_IPTV_PERF", "CATALOG_INDEX ms=${SystemClock.elapsedRealtime() - indexStart}")
                    }
                    saved=result.saved;verifiedAt=result.verifiedAt
                    catalogReady=true
                }
                val result=repository.channels(force){cached->
                    applyCatalog(cached)
                    repository.cachedGuideForDisplay(channels,guideSources(channels))?.let{guide=it}
                }
                applyCatalog(result)
                favoriteOrder=JaLiveTvOrder.reconcile(favoriteOrder,favorites,channels.map{it.id})
                groupOrders["All Favorites"]=favoriteOrder
                prefs.edit().putString("group-order:All Favorites",org.json.JSONArray(favoriteOrder).toString()).apply()
                saveOrder()
            }catch(e:CancellationException){throw e}catch(_:Exception){error="Channel catalog unavailable. Check your connection and retry."}
            finally{loading=false;catalogReady=true}
            if(channels.isEmpty())return@launch
            guideLoading=true;guideError=null
            val cacheStart = SystemClock.elapsedRealtime()
            val selectedGuideSources=guideSources(channels)
            val cachedGuide = repository.cachedGuideForDisplay(channels,selectedGuideSources)
            cachedGuide?.let{guide=it}
            android.util.Log.i("JA_IPTV_PERF", "GUIDE_CACHE hit=${cachedGuide != null} ms=${SystemClock.elapsedRealtime() - cacheStart}")
            val guideStart = SystemClock.elapsedRealtime()
            try{
                guide=repository.guide(channels,force,selectedGuideSources){partial->guide=partial}
                android.util.Log.i("JA_IPTV_PERF", "GUIDE_READY ms=${SystemClock.elapsedRealtime() - guideStart}")
            }
            catch(e:CancellationException){throw e}
            catch(_:Exception){guideError="Guide unavailable. Channels can still be played."}
            finally{guideLoading=false}
        }
    }
    private fun reloadGuide(){
        if(!catalogReady||channels.isEmpty())return
        scope.launch {
            val selectedGuideSources=guideSources(channels)
            guideLoading=true;guideError=null
            try {
                repository.cachedGuideForDisplay(channels,selectedGuideSources)?.let{guide=it}
                guide=repository.guide(channels,guideSources=selectedGuideSources){partial->guide=partial}
            }catch(e:CancellationException){throw e}
            catch(_:Exception){guideError="Guide unavailable. Channels can still be played."}
            finally{guideLoading=false}
        }
    }
}

private val ColorGold get() = JaDesignColors.primary
private val liveTimeFormat=DateTimeFormatter.ofPattern("h:mm a",Locale.US)
private fun time(value:Long):String=liveTimeFormat.withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(value))
private enum class JaNtvPinDialog { CREATE, UNLOCK_ADULT }

@Composable
internal fun JaLiveTvScreen(state:JaLiveTvState,weather:JaWeatherState,onMainMenu:()->Unit,
    matchTvFrameRate:Boolean=false,matchTvResolution:Boolean=false,matchStreamQuality:Boolean=false,
    useExoForEmbeddedStreams:Boolean=false,allowGeckoFallback:Boolean=true,exoMasterQueryFallback:Boolean=true,
    exoAdaptiveBandwidth:Boolean=false,
    iptvBuffer:JaIptvBuffer=JaIptvBuffer.DEFAULT,
    iptvLiveOffset:JaIptvLiveOffset=JaIptvLiveOffset.EXTRA_BUFFER,
    exoResizeMode:JaExoResizeMode=JaExoResizeMode.FIT,
    onExoResizeModeSelected:(JaExoResizeMode)->Unit={},modifier:Modifier=Modifier) {
    JaScaledUi { JaLiveTvScreenContent(state,weather,onMainMenu,matchTvFrameRate,matchTvResolution,
        matchStreamQuality,useExoForEmbeddedStreams,allowGeckoFallback,exoMasterQueryFallback,exoAdaptiveBandwidth,iptvBuffer,iptvLiveOffset,
        exoResizeMode,onExoResizeModeSelected,modifier) }
}

@Composable
private fun JaLiveTvScreenContent(state:JaLiveTvState,weather:JaWeatherState,onMainMenu:()->Unit,
    matchTvFrameRate:Boolean,matchTvResolution:Boolean,matchStreamQuality:Boolean,
    useExoForEmbeddedStreams:Boolean,allowGeckoFallback:Boolean,exoMasterQueryFallback:Boolean,exoAdaptiveBandwidth:Boolean,iptvBuffer:JaIptvBuffer,
    iptvLiveOffset:JaIptvLiveOffset,exoResizeMode:JaExoResizeMode,
    onExoResizeModeSelected:(JaExoResizeMode)->Unit,modifier:Modifier) {
    val scope=rememberCoroutineScope()
    val owner=LocalLifecycleOwner.current
    val appContext=LocalContext.current
    var resumed by remember{mutableStateOf(owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))}
    var groupsFocused by remember{mutableStateOf(false)}
    var sourcesFocused by remember{mutableStateOf(false)}
    var guideFocused by remember{mutableStateOf(false)}
    var previewFocused by remember { mutableStateOf(false) }
    var searchFocused by remember{mutableStateOf(false)}
    var focusedGroup by remember{mutableIntStateOf(0)}
    var focusedSource by remember{mutableIntStateOf(0)}
    var searchOpen by remember{mutableStateOf(false)}
    var menuChannel by remember{mutableStateOf<JaLiveChannel?>(null)}
    var epgSettingsChannel by remember{mutableStateOf<JaLiveChannel?>(null)}
    var epgRelaySettingsOpen by remember{mutableStateOf(false)}
    var pinDialog by remember{mutableStateOf<JaNtvPinDialog?>(null)}
    val menuGuard=remember{JaLiveTvGuideRules.MenuKeyGuard()}
    val searchFocus=remember{FocusRequester()}
    val jaButtonFocus=remember{FocusRequester()}
    val returnFocus=remember{FocusRequester()}
    DisposableEffect(state){onDispose{state.lockAdultOnly();state.stopPlayback()}}
    DisposableEffect(owner){val observer=LifecycleEventObserver{_,_->
        resumed=owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        if(!resumed)state.lockAdultOnly()
    }
        owner.lifecycle.addObserver(observer);onDispose{owner.lifecycle.removeObserver(observer)}}
    // Give a new guide its first load, then wait for playback to release the player.
    val automaticRefreshAllowed = resumed && !state.fullscreen &&
        (!state.catalogReady || !state.playerAttached)
    LaunchedEffect(automaticRefreshAllowed) {
        if (automaticRefreshAllowed) while (isActive) {
            withFrameNanos {}
            state.refresh()
            delay(900_000)
        }
    }
    var now by remember{mutableLongStateOf(System.currentTimeMillis())}
    LaunchedEffect(resumed,state.fullscreen){if(resumed&&!state.fullscreen)while(isActive){now=System.currentTimeMillis();delay(30_000)}}
    val epgChannelsById=remember(state.channels){state.channels.associateBy{it.id}}
    val programs=remember(state.guide,now/1_800_000,weather.zip,state.epgOffsets.toMap(),epgChannelsById){
        val shifted=state.guide?.byChannel.orEmpty().mapValues{(channelId,entries)->
            val channel=epgChannelsById[channelId]
            val shift=(channel?.let(state::epgOffset)?:0)*60_000L
            if(shift==0L)entries else entries.map{it.copy(start=it.start+shift,end=it.end+shift)}
        }
        shifted+mapOf(JA_WEATHER_CHANNEL to jaWeatherPrograms(now,weather.zip))
    }
    val start=now/1_800_000*1_800_000
    val finish=start+86_400_000
    val groups=remember(state.sourceGroups,state.channelsBySourceGroup,state.source,state.adultGroupEnabled,programs,now/30_000,finish){
        state.sourceGroups.filter{group->
            val inGroup=state.channelsBySourceGroup[state.source to group].orEmpty()
            inGroup.isNotEmpty()&&(group!="Adult Only"||state.source!="NTV"||state.adultGroupEnabled)&&(group!="With EPG"||inGroup.any{channel->
                programs[channel.id].orEmpty().any{JaLiveTvRules.hasGuide(it.start,it.end,it.title,now,finish)}
            })
        }
    }
    val candidates=remember(state.channelsBySourceGroup,state.source,state.view){
        state.channelsBySourceGroup[state.source to state.view].orEmpty()
    }
    val epgTimeBucket=if(state.view=="With EPG")now/30_000 else 0L
    val available=remember(candidates,state.query,state.view,state.source,state.adultOnlyUnlocked,state.favorites,state.guide,epgTimeBucket){candidates.filter{channel->
        (channel.id!=JA_WEATHER_CHANNEL||state.view=="All Favorites")
            &&((state.view!="All Favorites" && state.source!="Favorites")||channel.id in state.favorites)
            &&(!channel.categories.contains("ntv-adult-only")||state.source=="NTV"&&state.view=="Adult Only"&&state.adultOnlyUnlocked)
            &&(state.view!="With EPG"||programs[channel.id].orEmpty().any{JaLiveTvRules.hasGuide(it.start,it.end,it.title,now,finish)})
            &&channel.name.contains(state.query,true)}}
    val channelMap=remember(available){available.associateBy{it.id}}
    val availableIds=remember(available){available.map{it.id}}
    val visibleIds=remember(state.view,availableIds,state.movingId,state.draftOrder){state.order(state.view,availableIds)}
    val visible=remember(channelMap,visibleIds){visibleIds.mapNotNull{channelMap[it]}}
    fun focusPlaying(){
        val id=state.playingChannelId?:state.previewChannel?.id?:JA_WEATHER_CHANNEL
        if(id !in channelMap){state.query="";state.view=if(id==JA_WEATHER_CHANNEL)"All Favorites" else "United States"}
        state.returnChannel=id
    }
    var entryFocusRestored by remember { mutableStateOf(false) }
    LaunchedEffect(state.catalogReady,state.channels,state.fullscreen){
        if(!state.catalogReady||state.fullscreen)return@LaunchedEffect
        val restoreEntryFocus = !entryFocusRestored
        if(!restoreEntryFocus && state.channels.any { it.id == state.previewChannel?.id }) return@LaunchedEffect
        fun allowedToRestore(channel:JaLiveChannel)=!channel.categories.contains("ntv-adult-only")&&
            (state.source!="Favorites"||channel.id in state.favorites)
        val target=state.channels.firstOrNull{it.id==state.lastChannelId&&allowedToRestore(it)}
            ?:state.favoriteOrder.firstNotNullOfOrNull{id->state.channels.firstOrNull{it.id==id&&allowedToRestore(it)}}
            ?:state.channels.firstOrNull{allowedToRestore(it)}
            ?:return@LaunchedEffect
        withFrameNanos {}
        state.tune(target,false)
        if(!restoreEntryFocus) return@LaunchedEffect
        entryFocusRestored=true
        val targetGroup=if(target.id==JA_WEATHER_CHANNEL)"All Favorites"
            else state.view.takeIf{JaLiveTvRules.categoryMatches(it,target.categories)}
                ?:groups.firstOrNull{JaLiveTvRules.categoryMatches(it,target.categories)}
                ?: "United States"
        if(state.view!=targetGroup){state.view=targetGroup;withFrameNanos{}}
        state.returnChannel=target.id
    }
    LaunchedEffect(state.previewRequest){if(state.previewRequest>0){withFrameNanos{};runCatching{state.previewFocus.requestFocus()}}}
    fun focusGuide(){
        state.sidebarOpen=false
        state.returnChannel=state.focusedChannel?.takeIf{it in channelMap}?:visible.firstOrNull()?.id
    }
    fun selectGroup(group:String){
        if(state.source=="NTV"&&group=="Adult Only"&&!state.adultOnlyUnlocked){
            if(pinDialog==null)pinDialog=JaNtvPinDialog.UNLOCK_ADULT
            return
        }
        if(group!="Adult Only")state.lockAdultOnly()
        if(state.view!=group){state.finishMove(false);state.view=group;state.returnChannel=null}
    }
    fun selectSource(source:String){
        if(state.source==source)return
        state.lockAdultOnly()
        state.finishMove(false);state.source=source;state.query="";state.returnChannel=null
        // Keep focus on the selected source. The user can move into groups and
        // the guide with subsequent directional input when they choose.
        scope.launch{withFrameNanos{};runCatching{state.sourceFocus.requestFocus()}}
    }
    fun focusGroups(first:Boolean=false){
        state.sidebarOpen=true
        if(first)selectGroup(groups.firstOrNull()?:"Favorites")
        scope.launch{
            state.groupList.scrollToItem(groups.indexOf(state.view).coerceAtLeast(0))
            withFrameNanos{};withFrameNanos{};runCatching{state.groupFocus.requestFocus()}
        }
    }
    fun focusJaButton(){
        // Cancel any pending channel-row restore so it cannot steal focus back from ‹ JA.
        state.returnChannel=null
        scope.launch{withFrameNanos{};runCatching{jaButtonFocus.requestFocus()}}
    }
    fun openMenu(channel:JaLiveChannel,remote:Boolean){
        state.finishMove(false);menuGuard.open(remote);menuChannel=channel
    }
    fun closeMenu(){val channel=menuChannel;menuChannel=null;state.returnChannel=channel?.id}
    fun play(channel:JaLiveChannel){
        if(channel.categories.contains("ntv-adult-only")&&!(state.source=="NTV"&&state.view=="Adult Only"&&state.adultOnlyUnlocked)){
            if(state.source=="NTV")selectGroup("Adult Only")
            return
        }
        state.tune(channel, channel.embeddedPlayerUrl != null || state.previewChannel?.id == channel.id)
    }
    LaunchedEffect(state.view){if(state.appliedView!=state.view){
        if(state.returnChannel==null)state.list.scrollToItem(0);state.appliedView=state.view
    }}
    LaunchedEffect(state.movingId,visibleIds){if(state.movingId!=null&&state.movingId !in channelMap)state.finishMove(false)}
    LaunchedEffect(state.returnChannel,visibleIds,state.playerAttached,state.fullscreen){
        val id=state.returnChannel?:return@LaunchedEffect
        if(state.fullscreen)return@LaunchedEffect
        val index=visible.indexOfFirst{it.id==id}
        if(index<0){state.returnChannel=visible.firstOrNull()?.id;if(visible.isEmpty())focusGroups();return@LaunchedEffect}
        if(state.list.layoutInfo.visibleItemsInfo.none{it.key==id})state.list.scrollToItem(index)
        // Restore as soon as the selected row is recomposed. Waiting multiple
        // frames lets Android TV fall back to the header button during preview
        // player attachment, causing a visible focus jump.
        val restored=runCatching{returnFocus.requestFocus();true}.getOrDefault(false)
        // Keep the target until the preview view exists, then verify focus again.
        if(restored&&(state.playerAttached||id==JA_WEATHER_CHANNEL))state.returnChannel=null
    }
    BackHandler(!state.fullscreen&&menuChannel==null&&!searchOpen&&state.movingId==null&&(groupsFocused||sourcesFocused||guideFocused)){
        if(state.sidebarOpen&&(groupsFocused||sourcesFocused)){state.sidebarOpen=false;onMainMenu()} else focusGroups()
    }
    LaunchedEffect(state.source,groups){
        if(state.catalogReady&&state.view !in groups){
            val next=when{
                groups.contains("United States")&&state.source=="iptv-org.com"->"United States"
                groups.contains("DaddyLive USA")->"DaddyLive USA"
                else->groups.firstOrNull() ?: "Favorites"
            }
            state.view=next;state.returnChannel=null
        }
    }
    BackHandler(state.movingGroupId!=null){state.finishGroupMove(false)}
    BackHandler(state.movingId!=null){state.finishMove(false)}
    val scroll=state.timeline
    Column(modifier.fillMaxSize().background(JaDesignColors.background).windowInsetsPadding(WindowInsets.safeDrawing).padding(12.dp),
        verticalArrangement=Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment=Alignment.CenterVertically, horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            IptvButton(onClick=onMainMenu,modifier=Modifier.focusRequester(jaButtonFocus)) {
                Text("‹ Sections")
            }
            Text("JA IPTV", color=JaDesignColors.text, style=MaterialTheme.typography.titleLarge, modifier=Modifier.weight(1f))
            if (!state.sidebarOpen) IptvButton(onClick = { focusGroups() }) { Text("Groups") }
        }
        BoxWithConstraints(Modifier.fillMaxWidth().weight(1f).onPreviewKeyEvent{event->
        val key=event.nativeKeyEvent
        if(state.movingGroupId!=null)when(key.keyCode){
            KeyEvent.KEYCODE_DPAD_UP,KeyEvent.KEYCODE_DPAD_DOWN->{if(key.action==KeyEvent.ACTION_DOWN)state.moveGroup(if(key.keyCode==KeyEvent.KEYCODE_DPAD_UP)-1 else 1);true}
            KeyEvent.KEYCODE_DPAD_CENTER,KeyEvent.KEYCODE_ENTER,KeyEvent.KEYCODE_NUMPAD_ENTER->{if(key.action==KeyEvent.ACTION_UP)state.finishGroupMove(true);true}
            KeyEvent.KEYCODE_DPAD_LEFT,KeyEvent.KEYCODE_DPAD_RIGHT->true
            else->false
        } else if(state.movingId==null)false else when(key.keyCode){
            KeyEvent.KEYCODE_DPAD_UP,KeyEvent.KEYCODE_DPAD_DOWN->{if(key.action==KeyEvent.ACTION_DOWN)state.moveChannel(if(key.keyCode==KeyEvent.KEYCODE_DPAD_UP)-1 else 1);true}
            KeyEvent.KEYCODE_DPAD_CENTER,KeyEvent.KEYCODE_ENTER,KeyEvent.KEYCODE_NUMPAD_ENTER->{
                if(key.action==KeyEvent.ACTION_UP){if(state.suppressPickUpRelease)state.suppressPickUpRelease=false else state.finishMove(true)};true
            }
            KeyEvent.KEYCODE_DPAD_LEFT,KeyEvent.KEYCODE_DPAD_RIGHT->true
            else->false
        }
    }){
        val narrowSidebar = maxWidth < 600.dp
        val sourceWidth=if(state.sidebarOpen)minOf(126.dp,maxWidth*0.14f) else 0.dp
        val sidebarWidth=if(state.sidebarOpen)minOf(170.dp,maxWidth*0.20f) else 0.dp
        val guideWidth=(maxWidth-sourceWidth-sidebarWidth-if(state.sidebarOpen)16.dp else 0.dp).coerceAtLeast(100.dp)
        val channelWidth=(guideWidth*0.28f).coerceIn(140.dp,250.dp)
        val timelineWidth=(guideWidth-channelWidth).coerceAtLeast(1.dp)
        val minuteWidth=JaLiveTvGuideRules.pixelsPerMinute(timelineWidth.value.toDouble()).toFloat().dp
        val totalWidth=minuteWidth*1440
        val density=androidx.compose.ui.platform.LocalDensity.current
        val minutePixels=with(density){minuteWidth.toPx()}
        LaunchedEffect(minutePixels){
            val old=state.timelineScale;state.timelineScale=minutePixels
            if(old>0&&kotlin.math.abs(old-minutePixels)>0.01f){
                val remapped=JaLiveTvGuideRules.remapScroll(scroll.value,old.toDouble(),minutePixels.toDouble())
                withFrameNanos{};scroll.scrollTo(remapped)
            }
        }
        val firstMinute by remember(scroll,minutePixels){derivedStateOf{((scroll.value/minutePixels)/15).toInt()*15}}
        val previewWidth=minOf(300.dp,guideWidth*0.52f,maxHeight*0.28f*(16f/9))
        val previewHeight=previewWidth*(9f/16)
        Row(Modifier.fillMaxSize(),horizontalArrangement=Arrangement.spacedBy(8.dp)){
            if(state.sidebarOpen)Column(Modifier.width(sourceWidth).fillMaxHeight().background(JaDesignColors.surface,RoundedCornerShape(8.dp))
                .onFocusChanged{sourcesFocused=it.hasFocus}.focusGroup()
                .onPreviewKeyEvent{event->
                    val key=event.nativeKeyEvent
                    if(key.action!=KeyEvent.ACTION_DOWN)false else when(key.keyCode){
                        KeyEvent.KEYCODE_DPAD_UP->{if(focusedSource==0)focusJaButton();focusedSource==0}
                        KeyEvent.KEYCODE_DPAD_LEFT->{focusJaButton();true}
                        else->false
                    }
                }){
                Text("Source",Modifier.padding(start=10.dp,top=12.dp,bottom=8.dp),color=ColorGold,fontSize=15.sp)
                LazyColumn(state=state.sourceList,modifier=Modifier.fillMaxWidth().weight(1f),verticalArrangement=Arrangement.spacedBy(5.dp),contentPadding=PaddingValues(horizontal=5.dp,vertical=4.dp)){
                    items(JaLiveTvRules.sources(),key={it},contentType={"iptv-source"}){source->
                        IptvButton(onClick={selectSource(source)},compact=true,modifier=Modifier.fillMaxWidth()
                            .then(if(state.source==source)Modifier.focusRequester(state.sourceFocus) else Modifier)
                            .onFocusChanged{if(it.isFocused)focusedSource=JaLiveTvRules.sources().indexOf(source)},
                            active=state.source==source){
                            Text(when(source) { "iptv-org.com" -> "iptv-org"; "DaddyLive TV" -> "DaddyLive\nTV"; else -> source },
                                modifier=Modifier.semantics { contentDescription=source },fontSize=10.sp,maxLines=2,softWrap=false,overflow=TextOverflow.Ellipsis)
                        }
                    }
                }
            }
            if(state.sidebarOpen)Column(Modifier.width(sidebarWidth).fillMaxHeight().background(JaDesignColors.surface,RoundedCornerShape(8.dp))
                .onFocusChanged{groupsFocused=it.hasFocus}.focusGroup()
                .onPreviewKeyEvent{event->
                    val key=event.nativeKeyEvent
                    if(key.keyCode==KeyEvent.KEYCODE_DPAD_LEFT){
                        if(key.action==KeyEvent.ACTION_DOWN)scope.launch{state.sourceList.scrollToItem(JaLiveTvRules.sources().indexOf(state.source).coerceAtLeast(0));withFrameNanos{};runCatching{state.sourceFocus.requestFocus()}}
                        true
                    }else
                    if(key.keyCode==KeyEvent.KEYCODE_DPAD_UP&&!searchFocused&&focusedGroup==0){
                        // The Groups header owns search; Up from the first group reaches its icon.
                        if(key.action==KeyEvent.ACTION_DOWN)runCatching{searchFocus.requestFocus()}
                        true
                    }else{
                        val action=JaLiveTvGuideRules.groupKey(key.keyCode,focusedGroup,groups.size,searchFocused)
                        if(action==JaLiveTvGuideRules.DEFAULT)false else {
                            if(key.action==KeyEvent.ACTION_DOWN)when(action){
                                JaLiveTvGuideRules.SEARCH->runCatching{searchFocus.requestFocus()}
                                JaLiveTvGuideRules.FIRST_GROUP->focusGroups(true)
                                JaLiveTvGuideRules.GUIDE->focusGuide()
                            };true
                        }
                    }
                }){
                Row(Modifier.fillMaxWidth().padding(horizontal=if(narrowSidebar)4.dp else 8.dp),verticalAlignment=Alignment.CenterVertically){
                    Text(if(state.movingGroupId==null)"Groups" else "Move ${state.movingGroupId} · ↑/↓ move · OK save · Back cancel",
                        Modifier.weight(1f),color=ColorGold,fontSize=if(state.movingGroupId!=null)10.sp else if(narrowSidebar)12.sp else 16.sp,
                        maxLines=if(state.movingGroupId==null)1 else 2,overflow=TextOverflow.Ellipsis)
                    var focused by remember{mutableStateOf(false)}
                    IconButton(onClick={searchOpen=true},modifier=Modifier.size(if(narrowSidebar)30.dp else 40.dp).focusRequester(searchFocus)
                        .onFocusChanged{focused=it.isFocused;searchFocused=it.isFocused}
                        .border(if(focused)2.dp else 0.dp,if(focused)Color.White else Color.Transparent,RoundedCornerShape(6.dp))
                        .semantics{contentDescription="Search channels"}){
                        Canvas(Modifier.size(20.dp)){
                            val stroke=2.dp.toPx();val color=if(state.query.isNotBlank())ColorGold else Color.White
                            drawCircle(color,radius=size.minDimension*0.29f,center=Offset(size.width*0.40f,size.height*0.40f),style=Stroke(stroke))
                            drawLine(color,Offset(size.width*0.62f,size.height*0.62f),Offset(size.width*0.91f,size.height*0.91f),strokeWidth=stroke,cap=StrokeCap.Round)
                        }
                    }
                }
                LazyColumn(state=state.groupList,modifier=Modifier.fillMaxWidth().weight(1f),verticalArrangement=Arrangement.spacedBy(4.dp),contentPadding=PaddingValues(6.dp)){
                    items(groups, key = { it }, contentType = { "channel-group" }){group->
                        var focused by remember{mutableStateOf(false)}
                        Row(Modifier.fillMaxWidth()
                            .then(if(state.view==group||state.movingGroupId==group)Modifier.focusRequester(state.groupFocus) else Modifier)
                            .jaLiveSelect(onClick={if(state.movingGroupId==null){
                                selectGroup(group)
                                if(group!="Adult Only"||state.adultOnlyUnlocked)focusGuide()
                            }},
                                onMenu={},onFocus={hasFocus->
                                    focused=hasFocus
                                    if(hasFocus){
                                        focusedGroup=groups.indexOf(group);searchFocused=false
                                        // Protected group selection is an explicit OK action.
                                        if(state.movingGroupId==null&&group!="Adult Only")selectGroup(group)
                                    }
                                })
                            .background(if(state.movingGroupId==group)Color(0xFF75551E) else if(focused||state.view==group)ColorGold.copy(alpha=0.16f) else JaDesignColors.elevatedSurface,RoundedCornerShape(10.dp))
                            .border(1.dp,if(focused||state.view==group)ColorGold else Color.Transparent,RoundedCornerShape(10.dp))
                            .heightIn(min=40.dp).padding(horizontal=12.dp,vertical=9.dp),verticalAlignment=Alignment.CenterVertically){
                            Text(if(group=="Adult Only"&&!state.adultOnlyUnlocked)"Adult Only · PIN" else group,
                                color=if(focused||state.view==group)ColorGold else JaDesignColors.text,
                                fontSize=12.sp,maxLines=2,overflow=TextOverflow.Ellipsis)
                        }
                    }
                }
            }
            Column(Modifier.weight(1f).fillMaxHeight().onFocusChanged{guideFocused=it.hasFocus}.focusGroup(),verticalArrangement=Arrangement.spacedBy(6.dp)){
                Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)){
                    Box(Modifier.width(previewWidth).height(previewHeight).background(Color.Black,RoundedCornerShape(6.dp)).clipToBounds()
                        .focusRequester(state.previewFocus).onFocusChanged { previewFocused=it.isFocused }.border(if(previewFocused)2.dp else 0.dp,Color.White).onPreviewKeyEvent{event->
                            when(event.nativeKeyEvent.keyCode){
                                KeyEvent.KEYCODE_DPAD_DOWN->{if(event.nativeKeyEvent.action==KeyEvent.ACTION_DOWN)focusPlaying();true}
                                KeyEvent.KEYCODE_DPAD_UP->{if(event.nativeKeyEvent.action==KeyEvent.ACTION_DOWN)focusJaButton();true}
                                KeyEvent.KEYCODE_DPAD_CENTER,KeyEvent.KEYCODE_ENTER->{if(event.nativeKeyEvent.action==KeyEvent.ACTION_UP)state.fullscreen=true;true}
                                else->false
                            }
                        }.focusable()) {
                        val channel=state.previewChannel
                        if(channel==null)Text("Select a channel",Modifier.align(Alignment.Center),color=Color.LightGray,fontSize=12.sp)
                        else if(channel.id==JA_WEATHER_CHANNEL){
                            JaLivePresentation(state.fullscreen,{state.fullscreen=false;state.returnChannel=channel.id}){
                                JaWeatherStarView(weather,Modifier.fillMaxSize(),onReady={state.playbackStarted(channel)})
                            }
                        }
                        else if (channel.embeddedPlayerUrl != null) {
                            if (state.fullscreen) key(channel.id) {
                                JaLiveEmbeddedPlayback(
                                    channel.embeddedPlayerUrl, channel.name,
                                    isNtvStream = "source-ntv" in channel.categories,
                                    handoffProviderId = if ("source-daddylive" in channel.categories) "daddylive" else null,
                                    onClose = {
                                        state.fullscreen = false
                                        state.returnChannel = channel.id
                                    },
                                    onPlaying = { state.playbackStarted(channel) },
                                    onAttached = { state.playerAttached = it },
                                    fallbackUrls = channel.embeddedPlayerFallbackUrls,
                                    matchTvFrameRate=matchTvFrameRate,matchTvResolution=matchTvResolution,
                                    useExoForEmbeddedStreams=useExoForEmbeddedStreams,
                                    allowGeckoFallback=allowGeckoFallback,
                                    exoMasterQueryFallback=exoMasterQueryFallback,
                                    exoAdaptiveBandwidth=exoAdaptiveBandwidth,
                                    iptvBuffer=iptvBuffer,iptvLiveOffset=iptvLiveOffset,
                                    exoResizeMode=exoResizeMode,
                                    onExoResizeModeSelected=onExoResizeModeSelected,
                                    isFavorite=channel.id in state.favorites,
                                    onFavorite={state.setFavorite(channel.id,channel.id !in state.favorites)},
                                    onGuide={state.focusedChannel=channel.id;state.fullscreen=false;focusGuide()},
                                    onPreviousChannel={val index=visible.indexOfFirst{it.id==channel.id};visible.getOrNull(index-1)?.let(::play)},
                                    onNextChannel={val index=visible.indexOfFirst{it.id==channel.id};visible.getOrNull(index+1)?.let(::play)}
                                )
                            } else Text("Select the channel to watch", Modifier.align(Alignment.Center),
                                color = Color.LightGray, fontSize = 12.sp)
                        }
                        else key(channel.id){JaLiveTvPlayback(channel,state.repository,state.fullscreen,
                            matchTvFrameRate,matchTvResolution,
                            exoResizeMode=exoResizeMode,onExoResizeModeSelected=onExoResizeModeSelected,
                            onFullscreen={state.fullscreen=it;if(!it)state.returnChannel=channel.id.takeIf{id->id in channelMap}?:visible.firstOrNull()?.id},
                            onPlaying={state.playbackStarted(it)},onAttached={state.playerAttached=it},
                            isFavorite=channel.id in state.favorites,
                            onFavorite={state.setFavorite(channel.id,channel.id !in state.favorites)},
                            onGuide={state.focusedChannel=channel.id;state.fullscreen=false;focusGuide()},
                            onPreviousChannel={val index=visible.indexOfFirst{it.id==channel.id};visible.getOrNull(index-1)?.let(::play)},
                            onNextChannel={val index=visible.indexOfFirst{it.id==channel.id};visible.getOrNull(index+1)?.let(::play)})}
                    }
                    Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(4.dp)){
                        Text(state.previewChannel?.name?:"IPTV",color=Color.White,fontSize=16.sp,maxLines=2,overflow=TextOverflow.Ellipsis)
                        val current=programs[state.previewChannel?.id].orEmpty().firstOrNull{it.start<=now&&it.end>now}
                        Text(current?.title?:"Live television",color=Color.LightGray,fontSize=12.sp,maxLines=2,overflow=TextOverflow.Ellipsis)
                        current?.let{Text("${time(it.start)}–${time(it.end)}",color=Color.LightGray,fontSize=11.sp)}
                        Text("${state.view} · ${visible.size} channels",Modifier.clickable{focusGroups()}.padding(vertical=4.dp),color=ColorGold,fontSize=11.sp)
                        if(state.query.isNotBlank())Text("Search: ${state.query}",color=ColorGold,fontSize=11.sp,maxLines=1,overflow=TextOverflow.Ellipsis)
                        if(state.movingId!=null)Text("Moving: ${channelMap[state.movingId]?.name.orEmpty()}",color=ColorGold,fontSize=12.sp,maxLines=2)
                        else if(state.loading||state.guideLoading)Text(if(state.loading)"Updating channels…" else "Updating guide…",fontSize=11.sp,color=Color.LightGray)
                    }
                }
                state.error?.let{Text(it,color=Color(0xFFFFAAAA),fontSize=11.sp)}
                state.guideError?.let{Text(it,color=Color.LightGray,fontSize=11.sp)}
                if(visible.isEmpty()){
                    Text(if(state.guideLoading&&state.view=="With EPG")"Loading program schedules…" else "No matching channels",color=Color.LightGray,fontSize=12.sp)
                    if(!state.loading&&!state.guideLoading)IptvButton(onClick={state.refresh(true)}){Text("Refresh channels")}
                }
                Row(Modifier.fillMaxWidth().height(28.dp).background(JaDesignColors.elevatedSurface),verticalAlignment=Alignment.CenterVertically){
                    Text("Channel",Modifier.width(channelWidth).padding(start=6.dp),fontSize=12.sp,color=Color.White)
                    Row(Modifier.weight(1f).horizontalScroll(scroll)){
                        repeat(48){slot->Text(time(start+slot*1_800_000),Modifier.width(minuteWidth*30).padding(start=4.dp),fontSize=12.sp,maxLines=1,color=Color.White)}
                    }
                }
                LazyColumn(Modifier.fillMaxWidth().weight(1f),state=state.list,verticalArrangement=Arrangement.spacedBy(2.dp),contentPadding=PaddingValues(bottom=8.dp)){
                    items(visible, key = { it.id }, contentType = { "live-channel" }){channel->
                        val visibleStart=start+(firstMinute-15).coerceAtLeast(0)*60_000L
                        val visibleEnd=(start+(firstMinute+JaLiveTvGuideRules.WINDOW_MINUTES+15)*60_000L).coerceAtMost(finish)
                        val channelPrograms=programs[channel.id].orEmpty()
                        val allEntries=remember(channelPrograms,start,finish){channelPrograms.filter{it.end>start&&it.start<finish}}
                        val entries=remember(allEntries,visibleStart,visibleEnd){
                            val first=allEntries.indexOfFirst{it.end>visibleStart};val last=allEntries.indexOfLast{it.start<visibleEnd}
                            if(first<0||last<first)emptyList() else allEntries.subList((first-1).coerceAtLeast(0),(last+2).coerceAtMost(allEntries.size))
                        }
                        val playing=state.playingChannelId==channel.id
                        Row(Modifier.fillMaxWidth().height(48.dp),verticalAlignment=Alignment.CenterVertically){
                            JaLiveChannelButton(channel,playing,channel.id in state.favorites,state.movingId==channel.id,
                                modifier=Modifier.width(channelWidth).fillMaxHeight().then(if(state.returnChannel==channel.id)Modifier.focusRequester(returnFocus) else Modifier),
                                onFocus={state.focusedChannel=channel.id},onPlay={play(channel)},onMenu={remote->openMenu(channel,remote)},
                                onLeft={focusGroups()},onDragMove={state.moveChannel(it)},onDrop={state.finishMove(true)},onCancel={state.finishMove(false)})
                            Box(Modifier.weight(1f).fillMaxHeight().clipToBounds().horizontalScroll(scroll)){
                                Box(Modifier.width(totalWidth).fillMaxHeight().background(JaDesignColors.surface)){
                                    if(allEntries.isEmpty())JaLiveGuideCell("Guide unavailable",playing,false,
                                        Modifier.width(timelineWidth).fillMaxHeight(),{play(channel)},{remote->openMenu(channel,remote)})
                                    entries.forEach{program->key(program.channel,program.start,program.end,program.title){
                                        val left=minuteWidth*((program.start.coerceAtLeast(start)-start)/60000f)
                                        val width=minuteWidth*((program.end.coerceAtMost(finish)-program.start.coerceAtLeast(start))/60000f)
                                        JaLiveGuideCell(program.title,playing,program.start<=now&&program.end>now,
                                            Modifier.offset(x=left).width(width.coerceAtLeast(8.dp)).fillMaxHeight(),{play(channel)},{remote->openMenu(channel,remote)})
                                    }}
                                    Box(Modifier.offset(x=minuteWidth*((now-start)/60_000f)).width(1.dp).fillMaxHeight().background(ColorGold.copy(alpha=0.7f)))
                                }
                            }
                        }
                    }
                }
            }
        }
        }
    }
    if(searchOpen)AlertDialog(onDismissRequest={searchOpen=false;focusGroups()},title={Text("Search channels")},
        text={Column(verticalArrangement=Arrangement.spacedBy(8.dp)){
            Text(state.view,color=ColorGold)
            JaEntryField(state.query,{state.finishMove(false);state.returnChannel=null;state.query=it},Modifier.fillMaxWidth(),label={Text("Channel name")},
                initiallyEditing=true,keyboardOptions=androidx.compose.foundation.text.KeyboardOptions(imeAction=androidx.compose.ui.text.input.ImeAction.Search),
                keyboardActions=androidx.compose.foundation.text.KeyboardActions(onSearch={searchOpen=false;focusGroups()}))
        }},confirmButton={JaTextButton(onClick={searchOpen=false;focusGroups()}){Text("Done")}},
        dismissButton={JaTextButton(onClick={state.query="";state.returnChannel=null}){Text("Clear")}})
    pinDialog?.let{mode->
        JaNtvPinPrompt(mode,state.pinStore,
            onDismiss={pinDialog=null},
            onCreated={pinDialog=null;state.adultOnlyUnlocked=true;selectGroup("Adult Only")},
            onUnlocked={pinDialog=null;state.adultOnlyUnlocked=true;selectGroup("Adult Only")},
            onPinReset={pinDialog=JaNtvPinDialog.CREATE})
    }
    menuChannel?.let{channel->
        val isFavorite=channel.id in state.favorites
        JaLiveChannelMenu(channel,isFavorite,menuGuard,
            canReorder=channel.id in visibleIds,canReorderGroups=groups.isNotEmpty(),canRefresh=!state.loading&&!state.guideLoading,
            onClose={closeMenu()},onWatch={menuChannel=null;play(channel)},
            onEpgSettings={epgSettingsChannel=channel;closeMenu()},
            onEpgRelaySettings={menuChannel=null;epgRelaySettingsOpen=true},
            onFavorite={
                val index=visibleIds.indexOf(channel.id)
                val next=if(isFavorite && (state.view=="All Favorites"||state.source=="Favorites"))
                    visibleIds.getOrNull(index+1)?:visibleIds.getOrNull(index-1) else channel.id
                state.setFavorite(channel.id,!isFavorite)
                menuChannel=null
                state.returnChannel=next
            },
            onReorder={menuChannel=null;state.beginMove(channel.id,visibleIds,false)},
            onReorderGroups={
                menuChannel=null
                scope.launch{withFrameNanos{};state.beginGroupMove(state.view,groups);withFrameNanos{};runCatching{state.groupFocus.requestFocus()}}
            },
            onRefresh={closeMenu();state.refresh(true)})
    }
    epgSettingsChannel?.let{channel->
        JaLiveEpgChannelSettings(channel.name,state.sourceLabel(channel),
            state.guideSourceForScope(channel,false),state.offsetForScope(channel,false),
            state.guideSourceForScope(channel,true),state.offsetForScope(channel,true),
            onDismiss={epgSettingsChannel=null},onSave={sourceScope,url,offset->
                state.updateEpgSettings(channel,sourceScope,url,offset);epgSettingsChannel=null
            },onResetChannel={state.resetChannelEpgSettings(channel);epgSettingsChannel=null})
    }
    if(epgRelaySettingsOpen)JaLiveEpgRelaySettings(
        configured=state.epgRelayConfigured,
        enabled=state.epgRelayEnabled,
        onDismiss={epgRelaySettingsOpen=false},
        onSave={url->state.updateEpgRelayUrl(url).also{if(it)epgRelaySettingsOpen=false}},
        onEnabledChange=state::setEpgRelayEnabled,
        onClear={state.clearEpgRelayUrl().also{if(it)epgRelaySettingsOpen=false}}
    )
}

@Composable
private fun JaNtvPinPrompt(
    mode:JaNtvPinDialog,
    store:JaIptvPinStore,
    onDismiss:()->Unit,
    onCreated:()->Unit,
    onUnlocked:()->Unit,
    onPinReset:()->Unit
) {
    val scope=rememberCoroutineScope()
    val inputFocus=remember{FocusRequester()}
    val masterPasswordFocus=remember{FocusRequester()}
    var pin by remember(mode){mutableStateOf("")}
    var confirmation by remember(mode){mutableStateOf("")}
    var error by remember(mode){mutableStateOf("")}
    var working by remember(mode){mutableStateOf(false)}
    var logoTaps by remember(mode){mutableIntStateOf(0)}
    var showMasterPassword by remember(mode){mutableStateOf(false)}
    var masterPassword by remember(mode){mutableStateOf("")}
    var masterPasswordError by remember(mode){mutableStateOf("")}
    var resettingPin by remember(mode){mutableStateOf(false)}
    val creating=mode==JaNtvPinDialog.CREATE
    val valid=pin.length==6&&(!creating||confirmation.length==6)
    LaunchedEffect(mode){withFrameNanos{};runCatching{inputFocus.requestFocus()}}
    LaunchedEffect(showMasterPassword){withFrameNanos{};runCatching{
        if(showMasterPassword)masterPasswordFocus.requestFocus() else inputFocus.requestFocus()
    }}
    AlertDialog(
        onDismissRequest=onDismiss,
        properties=DialogProperties(securePolicy=androidx.compose.ui.window.SecureFlagPolicy.SecureOn),
        title={
            if(showMasterPassword) Text("Reset Adult Only PIN")
            else if(creating) Text("Create Adult Only PIN")
            else Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                Text("Adult Only",Modifier.weight(1f))
                IconButton(onClick={
                    logoTaps++
                    if(logoTaps>=10){
                        logoTaps=0
                        masterPassword=""
                        masterPasswordError=""
                        showMasterPassword=true
                    }
                },modifier=Modifier.size(48.dp)) {
                    Image(painterResource(R.mipmap.ic_launcher_foreground),
                        contentDescription="JA logo",
                        contentScale=ContentScale.Fit,
                        modifier=Modifier.size(42.dp))
                }
            }
        },
        text={Column(verticalArrangement=Arrangement.spacedBy(10.dp)){
            if(showMasterPassword) {
                Text("Enter the JA access password from Settings to reset this device’s Adult Only PIN.")
                OutlinedTextField(
                    value=masterPassword,
                    onValueChange={masterPassword=it.filter(Char::isDigit).take(6);masterPasswordError=""},
                    modifier=Modifier.fillMaxWidth().focusRequester(masterPasswordFocus),
                    label={Text("JA access password")},
                    singleLine=true,
                    visualTransformation=PasswordVisualTransformation(),
                    keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.NumberPassword)
                )
                if(masterPasswordError.isNotBlank())Text(masterPasswordError,color=MaterialTheme.colorScheme.error)
            } else {
                Text(if(creating)"Create a six-digit PIN to open the Adult Only group." else "Enter your six-digit PIN to open Adult Only channels.")
                OutlinedTextField(
                    value=pin,
                    onValueChange={value->pin=value.filter(Char::isDigit).take(6);error=""},
                    modifier=Modifier.fillMaxWidth().focusRequester(inputFocus),
                    label={Text(if(creating)"New PIN" else "6-digit PIN")},
                    singleLine=true,
                    visualTransformation=PasswordVisualTransformation(),
                    keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.NumberPassword)
                )
                if(creating)OutlinedTextField(
                    value=confirmation,
                    onValueChange={value->confirmation=value.filter(Char::isDigit).take(6);error=""},
                    modifier=Modifier.fillMaxWidth(),
                    label={Text("Confirm PIN")},
                    singleLine=true,
                    visualTransformation=PasswordVisualTransformation(),
                    keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.NumberPassword)
                )
                if(error.isNotBlank())Text(error,color=MaterialTheme.colorScheme.error)
            }
        }},
        confirmButton={IptvButton(
            enabled=if(showMasterPassword)masterPassword.length==6&&!resettingPin else valid&&!working,
            modifier=Modifier.widthIn(min=112.dp).height(40.dp),
            active=true,
            onClick={
            if(showMasterPassword) {
                if(masterPassword!=JA_TEST_UNLOCK_CODE){
                    masterPasswordError="That password is not correct."
                    return@IptvButton
                }
                resettingPin=true
                scope.launch {
                    val result=runCatching{withContext(Dispatchers.IO){store.clearPin()}}
                    resettingPin=false
                    result.onSuccess {
                        showMasterPassword=false
                        masterPassword=""
                        onPinReset()
                    }.onFailure { masterPasswordError="Could not reset the PIN on this device. Try again." }
                }
            } else {
                if(creating&&pin!=confirmation){error="PIN entries do not match.";return@IptvButton}
                working=true
                val submittedPin=pin
                scope.launch{
                    val result=runCatching{withContext(Dispatchers.Default){
                        if(creating){store.save(submittedPin);true}else store.verify(submittedPin)
                    }}
                    working=false
                    result.onSuccess{accepted->
                        if(!accepted)error="That PIN is incorrect. Try again."
                        else if(creating)onCreated() else onUnlocked()
                    }.onFailure{error="Could not save the PIN. Try again."}
                }
            }
        }){Text(if(showMasterPassword){if(resettingPin)"Resetting…" else "Reset PIN"} else if(working)"Checking…" else if(creating)"Create PIN" else "Unlock")}},
        dismissButton={IptvButton(
            modifier=Modifier.widthIn(min=96.dp).height(40.dp),
            onClick={
            if(showMasterPassword){showMasterPassword=false;masterPassword="";masterPasswordError=""}
            else onDismiss()
        }){Text(if(showMasterPassword)"Back" else "Cancel")}}
    )
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun Modifier.jaLiveSelect(onClick:()->Unit,onMenu:(Boolean)->Unit,onFocus:(Boolean)->Unit={}):Modifier{
    val scope=rememberCoroutineScope()
    var hold by remember{mutableStateOf<Job?>(null)}
    var longPress by remember{mutableStateOf(false)}
    var focused by remember{mutableStateOf(false)}
    val menu by rememberUpdatedState(onMenu);val click by rememberUpdatedState(onClick);val focus by rememberUpdatedState(onFocus)
    DisposableEffect(Unit){onDispose{hold?.cancel()}}
    return onFocusChanged{focused=it.isFocused;focus(it.isFocused);if(!it.isFocused)hold?.cancel()}
        .onPreviewKeyEvent{event->val key=event.nativeKeyEvent
            if(key.keyCode !in listOf(KeyEvent.KEYCODE_DPAD_CENTER,KeyEvent.KEYCODE_ENTER,KeyEvent.KEYCODE_NUMPAD_ENTER))false else{
                if(key.action==KeyEvent.ACTION_DOWN&&key.repeatCount==0){
                    longPress=false;hold?.cancel();hold=scope.launch{delay(android.view.ViewConfiguration.getLongPressTimeout().toLong());longPress=true;menu(true)}
                }else if(key.action==KeyEvent.ACTION_UP){hold?.cancel();if(!longPress&&!key.isCanceled&&focused)click()}
                true
            }
        }.combinedClickable(onClick=onClick,onLongClick={onMenu(false)})
}

@Composable
private fun JaLiveChannelButton(channel:JaLiveChannel,playing:Boolean,favorite:Boolean,moving:Boolean,modifier:Modifier,
    onFocus:()->Unit,onPlay:()->Unit,onMenu:(Boolean)->Unit,onLeft:()->Unit,onDragMove:(Int)->Unit,onDrop:()->Unit,onCancel:()->Unit){
    var focused by remember{mutableStateOf(false)}
    val threshold=with(androidx.compose.ui.platform.LocalDensity.current){48.dp.toPx()}
    val move by rememberUpdatedState(onDragMove);val drop by rememberUpdatedState(onDrop);val cancel by rememberUpdatedState(onCancel)
    val contentColor=if(moving)Color.White else if(playing||focused)ColorGold else JaDesignColors.text
    Row(modifier.onPreviewKeyEvent{event->
        if(event.nativeKeyEvent.keyCode==KeyEvent.KEYCODE_DPAD_LEFT){if(event.nativeKeyEvent.action==KeyEvent.ACTION_DOWN)onLeft();true}else false
    }.jaLiveSelect(onPlay,onMenu){focused=it;if(it)onFocus()}
        .then(if(moving)Modifier.pointerInput(channel.id,threshold){var distance=0f
            detectVerticalDragGestures(onDragEnd={drop()},onDragCancel={cancel()}){change,dy->
                change.consume();distance+=dy
                while(kotlin.math.abs(distance)>=threshold){val direction=if(distance>0)1 else -1;move(direction);distance-=threshold*direction}
            }
        } else Modifier)
        .background(if(moving)Color(0xFF75551E) else if(playing||focused)ColorGold.copy(alpha=0.16f) else JaDesignColors.surface,RoundedCornerShape(8.dp))
        .border(1.dp,if(focused||moving||playing)ColorGold else Color.Transparent,RoundedCornerShape(8.dp))
        .padding(horizontal=6.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)){
        Text(if(favorite)"★" else "",Modifier.width(12.dp),color=contentColor,fontSize=12.sp)
        if(channel.logo.isNotBlank())AsyncImage(channel.logo,null,Modifier.size(28.dp))
        Text(if(channel.id==JA_WEATHER_CHANNEL)"1 · ${channel.name}" else channel.name,Modifier.weight(1f),fontSize=13.sp,maxLines=1,overflow=TextOverflow.Ellipsis,color=contentColor)
    }
}

@Composable
private fun JaLiveGuideCell(title:String,playing:Boolean,current:Boolean,modifier:Modifier,onClick:()->Unit,onMenu:(Boolean)->Unit){
    var focused by remember{mutableStateOf(false)}
    Box(modifier.padding(end=2.dp).jaLiveSelect(onClick,onMenu){focused=it}
        .background(if(focused)ColorGold.copy(alpha=0.18f) else if(current)JaDesignColors.surface else JaDesignColors.elevatedSurface,RoundedCornerShape(6.dp))
        .border(1.dp,if(focused)ColorGold else Color.Transparent,RoundedCornerShape(6.dp))
        .padding(horizontal=8.dp),contentAlignment=Alignment.CenterStart){
        Text(title,color=if(focused)ColorGold else JaDesignColors.text,fontSize=13.sp,maxLines=1,overflow=TextOverflow.Ellipsis)
    }
}

@Composable
private fun JaLiveChannelMenu(channel:JaLiveChannel,favorite:Boolean,guard:JaLiveTvGuideRules.MenuKeyGuard,
    canReorder:Boolean,canReorderGroups:Boolean,canRefresh:Boolean,onClose:()->Unit,onWatch:()->Unit,onFavorite:()->Unit,
    onEpgSettings:()->Unit,onEpgRelaySettings:()->Unit,onReorder:()->Unit,onReorderGroups:()->Unit,onRefresh:()->Unit){
    val first=remember{FocusRequester()}
    Dialog(onDismissRequest=onClose,properties=DialogProperties(usePlatformDefaultWidth=false)){
        LaunchedEffect(Unit){withFrameNanos{};first.requestFocus()}
        Box(Modifier.fillMaxSize().onPreviewKeyEvent{event->val key=event.nativeKeyEvent
            if(key.keyCode in listOf(KeyEvent.KEYCODE_DPAD_CENTER,KeyEvent.KEYCODE_ENTER,KeyEvent.KEYCODE_NUMPAD_ENTER))
                guard.consume(key.action==KeyEvent.ACTION_DOWN,key.action==KeyEvent.ACTION_UP,key.repeatCount)
            else if(key.keyCode==KeyEvent.KEYCODE_DPAD_LEFT){if(key.action==KeyEvent.ACTION_DOWN)onClose();true}else false
        }){
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha=0.45f)).focusProperties{canFocus=false}.clickable(onClick=onClose))
            Column(Modifier.align(Alignment.CenterEnd).widthIn(max=340.dp).fillMaxWidth().fillMaxHeight().background(Color(0xFF1B2735))
                .padding(18.dp),verticalArrangement=Arrangement.spacedBy(10.dp)){
                Text("Group / Channel Options",color=ColorGold,fontSize=20.sp)
                Text(channel.name,color=Color.White,fontSize=16.sp,maxLines=2,overflow=TextOverflow.Ellipsis)
                Spacer(Modifier.height(6.dp))
                IptvButton(onClick=onWatch,modifier=Modifier.fillMaxWidth().focusRequester(first)){Text("Watch fullscreen")}
                IptvButton(onClick=onEpgSettings,modifier=Modifier.fillMaxWidth()){Text("EPG source and time offset")}
                IptvButton(onClick=onEpgRelaySettings,modifier=Modifier.fillMaxWidth()){Text("EPG Relay guide settings")}
                IptvButton(onClick=onFavorite,modifier=Modifier.fillMaxWidth()){Text(if(favorite)"Remove from Favorites" else "Add to Favorites")}
                IptvButton(onClick=onReorder,enabled=canReorder,modifier=Modifier.fillMaxWidth()){Text("Reorder channels")}
                IptvButton(onClick=onReorderGroups,enabled=canReorderGroups,modifier=Modifier.fillMaxWidth()){Text("Reorder groups")}
                IptvButton(onClick=onRefresh,enabled=canRefresh,modifier=Modifier.fillMaxWidth()){Text("Refresh channels and guide")}
                IptvButton(onClick=onClose,modifier=Modifier.fillMaxWidth()){Text("Close")}
            }
        }
    }
}

@Composable
private fun JaLiveEpgRelaySettings(configured:Boolean,enabled:Boolean,onDismiss:()->Unit,onSave:(String)->Boolean,
    onEnabledChange:(Boolean)->Boolean,onClear:()->Boolean){
    var value by remember{mutableStateOf("")}
    var error by remember{mutableStateOf("")}
    val focus=remember{FocusRequester()}
    AlertDialog(onDismissRequest=onDismiss,title={Text("EPG Relay guide")},
        text={Column(verticalArrangement=Arrangement.spacedBy(8.dp)){
            Text(if(configured)"A private feed link is saved encrypted on this device." else "Paste the private XMLTV feed link from your EPG Relay guide.",
                color=Color(0xFFCBD5DE),fontSize=13.sp)
            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,
                horizontalArrangement=Arrangement.SpaceBetween){
                Column(Modifier.weight(1f)){
                    Text("Use EPG Relay",color=Color.White)
                    Text(if(enabled)"Enabled for channels without a channel-specific guide." else "Disabled; JA uses the other configured guide sources.",
                        color=Color(0xFFCBD5DE),fontSize=12.sp)
                }
                Switch(checked=enabled,enabled=configured,onCheckedChange={onEnabledChange(it)})
            }
            JaEntryField(value=value,onValueChange={value=it;error=""},modifier=Modifier.fillMaxWidth().focusRequester(focus),
                label={Text("Private EPG Relay XMLTV URL")},singleLine=true,
                keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Uri,imeAction=androidx.compose.ui.text.input.ImeAction.Done))
            Text("JA refreshes this guide in the background about every 6 hours when network access is available.",
                color=Color(0xFFCBD5DE),fontSize=12.sp)
            if(error.isNotBlank())Text(error,color=MaterialTheme.colorScheme.error)
        }},
        confirmButton={JaTextButton(onClick={
            val candidate=value.trim()
            if(!JaEpgRelayStore.isAllowedUrl(candidate))error="Paste a valid HTTPS XMLTV URL from epgrelay.com."
            else if(onSave(candidate)){value=""}else error="JA could not save the private feed link."
        },enabled=value.isNotBlank()){Text("Save and refresh")}},
        dismissButton={Row(horizontalArrangement=Arrangement.spacedBy(6.dp),verticalAlignment=Alignment.CenterVertically){
            if(configured)JaTextButton(onClick={if(!onClear())error="JA could not remove the saved feed."}){Text("Remove saved feed")}
            JaTextButton(onClick=onDismiss){Text("Cancel")}
        }})
    LaunchedEffect(Unit){withFrameNanos{};runCatching{focus.requestFocus()}}
}

@Composable
private fun JaLiveEpgChannelSettings(channelName:String,sourceName:String,
    channelSource:String,channelOffset:Int,sourceSource:String,sourceOffset:Int,
    onDismiss:()->Unit,onSave:(Boolean,String,Int)->Unit,onResetChannel:()->Unit){
    val defaultUrl=""
    val usUrl="https://iptv-epg.org/files/epg-us.xml"
    val gbUrl="https://iptv-epg.org/files/epg-gb.xml"
    var sourceScope by remember(channelName,sourceName){mutableStateOf(false)}
    var source by remember(channelName,channelSource,sourceSource){mutableStateOf(channelSource)}
    var offset by remember(channelName,channelOffset,sourceOffset){mutableIntStateOf(channelOffset)}
    var customUrl by remember(channelName,channelSource,sourceSource){mutableStateOf(channelSource.takeIf{it !in setOf(defaultUrl,usUrl,gbUrl)}.orEmpty())}
    var offsetText by remember(channelName,channelOffset,sourceOffset){mutableStateOf(channelOffset.toString())}
    var error by remember{mutableStateOf("")}
    val first=remember{FocusRequester()}
    AlertDialog(onDismissRequest=onDismiss,title={Text("EPG settings")},
        text={Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)){
            Text(channelName,color=Color(0xFFCBD5DE),maxLines=2,overflow=TextOverflow.Ellipsis)
            Text("Apply to",color=Color.White)
            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp)){
                IptvButton(onClick={sourceScope=false;source=channelSource;offset=channelOffset;offsetText=channelOffset.toString();customUrl=channelSource.takeIf{it !in setOf(defaultUrl,usUrl,gbUrl)}.orEmpty()},modifier=Modifier.weight(1f)){
                    Text(if(!sourceScope)"✓ This channel" else "This channel")
                }
                IptvButton(onClick={sourceScope=true;source=sourceSource;offset=sourceOffset;offsetText=sourceOffset.toString();customUrl=sourceSource.takeIf{it !in setOf(defaultUrl,usUrl,gbUrl)}.orEmpty()},modifier=Modifier.weight(1f)){
                    Text(if(sourceScope)"✓ All $sourceName channels" else "All $sourceName channels",maxLines=2)
                }
            }
            if(!sourceScope)IptvButton(onClick=onResetChannel,modifier=Modifier.fillMaxWidth()){
                Text("Clear channel overrides · use $sourceName defaults",maxLines=2)
            }
            Text("Guide source")
            IptvButton(onClick={source=defaultUrl},modifier=Modifier.fillMaxWidth().focusRequester(first)){
                Text(if(source==defaultUrl)"✓ JA default guide" else "JA default guide")
            }
            IptvButton(onClick={source=usUrl},modifier=Modifier.fillMaxWidth()){
                Text(if(source==usUrl)"✓ United States · IPTV-EPG.org" else "United States · IPTV-EPG.org")
            }
            IptvButton(onClick={source=gbUrl},modifier=Modifier.fillMaxWidth()){
                Text(if(source==gbUrl)"✓ United Kingdom · IPTV-EPG.org" else "United Kingdom · IPTV-EPG.org")
            }
            Text("For other countries, copy the XMLTV feed URL from iptv-epg.org/guides and use the custom URL below.",fontSize=12.sp,color=Color(0xFFCBD5DE))
            IptvButton(onClick={source=customUrl},modifier=Modifier.fillMaxWidth()){
                Text(if(source !in setOf(defaultUrl,usUrl,gbUrl))"✓ Custom XMLTV URL" else "Use custom XMLTV URL")
            }
            JaEntryField(value=customUrl,onValueChange={customUrl=it;source=it},modifier=Modifier.fillMaxWidth(),
                label={ Text("HTTPS XMLTV feed URL") },singleLine=true,
                keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Uri,imeAction=androidx.compose.ui.text.input.ImeAction.Done))
            Text("Time offset",modifier=Modifier.padding(top=4.dp))
            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(6.dp)){
                IptvButton(onClick={offset=(offset-60).coerceIn(-720,720);offsetText=offset.toString()}){Text("−60m")}
                IptvButton(onClick={offset=(offset-15).coerceIn(-720,720);offsetText=offset.toString()}){Text("−15m")}
                IptvButton(onClick={offset=(offset+15).coerceIn(-720,720);offsetText=offset.toString()}){Text("+15m")}
                IptvButton(onClick={offset=(offset+60).coerceIn(-720,720);offsetText=offset.toString()}){Text("+60m")}
            }
            JaEntryField(value=offsetText,onValueChange={value->
                offsetText=value.filterIndexed{index,char->char.isDigit()||(index==0&&char=='-')}.take(4)
                offsetText.toIntOrNull()?.let{offset=it.coerceIn(-720,720)}
            },modifier=Modifier.fillMaxWidth(),label={ Text("Offset in minutes (−720 to +720)") },singleLine=true,
                keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Number,imeAction=androidx.compose.ui.text.input.ImeAction.Done))
            Text("Current offset: ${if(offset>=0)"+" else ""}${offset} minutes",fontSize=12.sp,color=Color(0xFFCBD5DE))
            if(error.isNotBlank())Text(error,color=MaterialTheme.colorScheme.error)
        }},
        confirmButton={JaTextButton(onClick={
            val chosen=source.trim()
            val host=runCatching{java.net.URI(chosen).host?.lowercase(Locale.ROOT).orEmpty()}.getOrDefault("")
            if(chosen.isNotBlank()&&(!chosen.matches(Regex("https://[^\\s]+",RegexOption.IGNORE_CASE))||!(host=="iptv-epg.org"||host.endsWith(".iptv-epg.org"))))error="Use an HTTPS XMLTV feed URL from iptv-epg.org/guides."
            else onSave(sourceScope,chosen,offsetText.toIntOrNull()?.coerceIn(-720,720)?:offset)
        }){Text("Save")}},
        dismissButton={JaTextButton(onClick=onDismiss){Text("Cancel")}})
    LaunchedEffect(Unit){withFrameNanos{};runCatching{first.requestFocus()}}
}

/** Uses the Music controls' focus and selection treatment without changing guide geometry. */
@Composable
private fun IptvButton(onClick: () -> Unit, modifier: Modifier = Modifier, active: Boolean = false,
    enabled: Boolean = true, compact: Boolean = false, content: @Composable RowScope.() -> Unit) {
    if (!compact) {
        MusicButton("", onClick, modifier, active, enabled, content)
        return
    }
    var focused by remember { mutableStateOf(false) }
    val highlighted = active || focused
    JaButton(onClick=onClick, enabled=enabled, modifier=modifier.heightIn(min=44.dp).onFocusChanged { focused=it.isFocused },
        shape=RoundedCornerShape(10.dp), contentPadding=PaddingValues(horizontal=4.dp, vertical=6.dp),
        border=BorderStroke(1.dp,if(highlighted)ColorGold else JaDesignColors.border),
        colors=ButtonDefaults.buttonColors(
            containerColor=if(highlighted)ColorGold.copy(alpha=0.16f) else JaDesignColors.surface,
            contentColor=if(highlighted)ColorGold else JaDesignColors.text),
        content=content)
}

@Composable
private fun JaLiveEmbeddedPlayback(
    url: String, name: String, onClose: () -> Unit, onPlaying: () -> Unit, onAttached: (Boolean) -> Unit,
    isNtvStream: Boolean = false,
    handoffProviderId: String? = null,
    fallbackUrls: List<String> = emptyList(),matchTvFrameRate:Boolean=false,matchTvResolution:Boolean=false,
    useExoForEmbeddedStreams:Boolean=false,allowGeckoFallback:Boolean=true,
    exoMasterQueryFallback:Boolean=true,
    exoAdaptiveBandwidth:Boolean=false,
    iptvBuffer:JaIptvBuffer=JaIptvBuffer.DEFAULT,iptvLiveOffset:JaIptvLiveOffset=JaIptvLiveOffset.EXTRA_BUFFER,
    exoResizeMode:JaExoResizeMode=JaExoResizeMode.FIT,
    onExoResizeModeSelected:(JaExoResizeMode)->Unit={},
    isFavorite:Boolean=false,onFavorite:()->Unit={},onGuide:()->Unit={},
    onPreviousChannel:()->Unit={},onNextChannel:()->Unit={}
) {
    var frameMatcher by remember(url){mutableStateOf<JaTvFrameRateMatcher?>(null)}
    var fallbackIndex by remember(url) { mutableIntStateOf(0) }
    val activeUrl=(listOf(url)+fallbackUrls).getOrElse(fallbackIndex){url}
    val attached by rememberUpdatedState(onAttached)
    DisposableEffect(Unit) {
        attached(true)
        onDispose { attached(false) }
    }
    var failed by remember(activeUrl) { mutableStateOf(false) }
    JaLivePresentation(true, onClose) {
        JaLiveFrameMatcherHost(matchTvFrameRate,matchTvResolution){frameMatcher=it}
        if (failed) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("Channel unavailable", color = Color.White)
                    TvFocusButton(onClick = { failed = false }) { Text("Retry") }
                    TvFocusButton(onClick = onClose) { Text("Back to guide") }
                }
            }
        } else Box(Modifier.fillMaxSize().background(Color.Black)) {
          GeckoExperimentalPlayer(url = activeUrl, diagnosticsLabel = name, overlayGuardEnabled = isNtvStream,
            providerId = handoffProviderId,
            enableExoHandoff = useExoForEmbeddedStreams,
            allowGeckoFallback = allowGeckoFallback,
            propagateSameOriginMasterQuery = exoMasterQueryFallback,
            exoAdaptiveBandwidth = exoAdaptiveBandwidth,
            exoResizeMode = exoResizeMode,
            onExoResizeModeSelected = onExoResizeModeSelected,
            exoIptvBuffer=iptvBuffer,exoLiveOffset=iptvLiveOffset,
            showGuideButton=true,isFavorite=isFavorite,onToggleFavorite=onFavorite,
            onOpenGuide=onGuide,onPreviousChannel=onPreviousChannel,onNextChannel=onNextChannel,
            onMediaStarted = onPlaying, frameRateMatcher=frameMatcher,matchStreamQuality=false,onFatalError = {
                if(fallbackIndex<fallbackUrls.size)fallbackIndex++ else failed=true
            })
          if (handoffProviderId == "daddylive") {
              // Mask the bright edge produced by some embedded live players.
              Box(Modifier.matchParentSize().border(10.dp, Color.Black))
          }
        }
    }
}

/** A single session owns playback; fullscreen only changes the view hosting that session. */
@Composable
private fun JaLiveTvPlayback(channel:JaLiveChannel,repository:JaLiveTvRepository,fullscreen:Boolean,
    matchTvFrameRate:Boolean,matchTvResolution:Boolean,
    exoResizeMode:JaExoResizeMode,onExoResizeModeSelected:(JaExoResizeMode)->Unit,
    onFullscreen:(Boolean)->Unit,onPlaying:(JaLiveChannel)->Unit,onAttached:(Boolean)->Unit,
    isFavorite:Boolean,onFavorite:()->Unit,onGuide:()->Unit,
    onPreviousChannel:()->Unit,onNextChannel:()->Unit) {
    var revision by remember(channel.id){mutableIntStateOf(0)}
    var resolved by remember(channel.id){mutableStateOf<JaLiveChannel?>(null)}
    var resolveError by remember(channel.id){mutableStateOf(false)}
    LaunchedEffect(channel.id,revision){
        resolved=null;resolveError=false
        resolved=try{repository.playbackChannel(channel,revision>0)}catch(e:CancellationException){throw e}catch(_:Exception){resolveError=true;null}
        Log.i("JA_LIVE_TV","SOURCES_READY channel=${channel.id} count=${resolved?.urls?.size}")
    }
    val ready=resolved
    if(ready==null){
        JaLivePresentation(fullscreen,{onFullscreen(false)}){
            Box(Modifier.fillMaxSize().background(Color.Black),contentAlignment=Alignment.Center){
                if(resolveError)Column(horizontalAlignment=Alignment.CenterHorizontally){
                    Text("Channel unavailable",color=Color.White,fontSize=12.sp)
                    TvFocusButton(onClick={revision++}){Text("Retry")}
                }else Text("Connecting…",color=Color.White,fontSize=12.sp)
            }
        }
    }else key(revision){JaLiveTvSession(ready,fullscreen,onRetry={revision++},
        matchTvFrameRate=matchTvFrameRate,matchTvResolution=matchTvResolution,
        exoResizeMode=exoResizeMode,onExoResizeModeSelected=onExoResizeModeSelected,
        onClose={onFullscreen(false)},onFullscreen={onFullscreen(true)},onPlaying=onPlaying,onAttached=onAttached,
        isFavorite=isFavorite,onFavorite=onFavorite,onGuide=onGuide,
        onPreviousChannel=onPreviousChannel,onNextChannel=onNextChannel)}
}

@Composable
internal fun JaLivePresentation(fullscreen:Boolean,onClose:()->Unit,content:@Composable ()->Unit){
    if(fullscreen)Dialog(onDismissRequest=onClose,properties=DialogProperties(usePlatformDefaultWidth=false,decorFitsSystemWindows=false)){
        val view=LocalView.current
        DisposableEffect(view){
            val window=(view.parent as? DialogWindowProvider)?.window
            window?.let{
                WindowCompat.getInsetsController(it,view).apply{
                    hide(WindowInsetsCompat.Type.systemBars())
                    systemBarsBehavior=WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                }
            }
            onDispose{}
        }
        Box(Modifier.fillMaxSize().background(Color.Black)){content()}
    }else content()
}

@Composable
private fun JaLiveFrameMatcherHost(enabled:Boolean,preferSourceResolution:Boolean,onMatcher:(JaTvFrameRateMatcher?)->Unit){
    val context=LocalContext.current
    val activity=context as? Activity
    val view=LocalView.current
    val window=(view.parent as? DialogWindowProvider)?.window?:activity?.window
    val callback by rememberUpdatedState(onMatcher)
    val matcher=remember(activity,window,enabled,preferSourceResolution){
        if(enabled&&activity!=null&&window!=null)JaTvFrameRateMatcher(activity,preferSourceResolution,window) else null
    }
    SideEffect{callback(matcher)}
    DisposableEffect(matcher){onDispose{matcher?.close();callback(null)}}
}

private data class JaLiveReconnect(val target:Int,val reason:String,val delayMs:Long)

internal enum class JaIptvBuffer(
    val label: String, val minMs: Int = 0, val maxMs: Int = 0,
    val startupMs: Int = 0, val rebufferMs: Int = 0
) {
    SMALL("Small", 10_000, 25_000, 1_500, 3_000),
    DEFAULT("Default"),
    LARGE("Large", 60_000, 90_000, 2_000, 4_000),
    EXTRA_LARGE("Extra large", 75_000, 120_000, 2_500, 6_000),
    MAXIMUM("Maximum (150 sec)", 100_000, 150_000, 3_000, 8_000)
}

internal enum class JaIptvLiveOffset(val label: String, val targetMs: Long) {
    LOW_LATENCY("12 seconds", 12_000L),
    EXTRA_BUFFER("24 seconds", 24_000L)
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
private fun JaLiveTvSession(channel:JaLiveChannel,fullscreen:Boolean,onRetry:()->Unit,onClose:()->Unit,
    matchTvFrameRate:Boolean,matchTvResolution:Boolean,
    exoResizeMode:JaExoResizeMode,onExoResizeModeSelected:(JaExoResizeMode)->Unit,
    onFullscreen:()->Unit,onPlaying:(JaLiveChannel)->Unit,onAttached:(Boolean)->Unit,
    isFavorite:Boolean,onFavorite:()->Unit,onGuide:()->Unit,
    onPreviousChannel:()->Unit,onNextChannel:()->Unit) {
    val context=LocalContext.current
    val buffer = remember(context) { PlayerControlSettings(context).iptvBuffer }
    var frameMatcher by remember(channel){mutableStateOf<JaTvFrameRateMatcher?>(null)}
    val owner=LocalLifecycleOwner.current
    var resumed by remember{mutableStateOf(owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))}
    var wantsPlayback by remember(channel){mutableStateOf(true)}
    var source by remember(channel){mutableIntStateOf(0)}
    var generation by remember(channel){mutableIntStateOf(0)}
    val failures=remember(channel){IntArray(channel.urls.size)}
    val ended=remember(channel){BooleanArray(channel.urls.size)}
    var recovery by remember(channel){mutableStateOf<JaLiveReconnect?>(null)}
    var error by remember(channel){mutableStateOf<String?>(null)}
    val reportPlaying by rememberUpdatedState(onPlaying)
    val reportAttached by rememberUpdatedState(onAttached)
    val preferredAudioLanguage = remember(context) { PlayerControlSettings(context).exoPreferredAudioLanguage }
    val trackSelector=remember(channel,source,generation,preferredAudioLanguage){
        DefaultTrackSelector(context).apply {
            JaExoAudioLanguage.apply(this, preferredAudioLanguage, "JA_IPTV_PLAYER", "iptv-native")
        }
    }
    var playerReady by remember(channel,source,generation){mutableStateOf(false)}
    var decoderCounters by remember(channel,source,generation){mutableStateOf<DecoderCounters?>(null)}
    var videoWidth by remember(channel,source,generation){mutableIntStateOf(0)}
    var videoHeight by remember(channel,source,generation){mutableIntStateOf(0)}
    val analyticsListener=remember(channel,source,generation){object:AnalyticsListener{
        override fun onVideoEnabled(eventTime:AnalyticsListener.EventTime,counters:DecoderCounters){decoderCounters=counters}
        override fun onVideoDisabled(eventTime:AnalyticsListener.EventTime,counters:DecoderCounters){
            if(decoderCounters===counters)decoderCounters=null
        }
        override fun onVideoSizeChanged(eventTime:AnalyticsListener.EventTime,videoSize:VideoSize){
            videoWidth=videoSize.width;videoHeight=videoSize.height
            Log.i("JA_IPTV_PLAYER","VIDEO_SIZE channel=${channel.id} size=${videoSize.width}x${videoSize.height}")
        }
    }}
    val player=remember(channel,source,generation,preferredAudioLanguage){
        val headers=channel.headers[channel.urls[source]].orEmpty()
        val http=DefaultHttpDataSource.Factory().setAllowCrossProtocolRedirects(true)
            .setUserAgent(headers["User-Agent"]?:"JA/2.5.0").setDefaultRequestProperties(headers)
        val builder = ExoPlayer.Builder(context)
            .setTrackSelector(trackSelector)
            .setMediaSourceFactory(JaExoMediaSourceFactory.create(
                dataSourceFactory = DefaultDataSource.Factory(context, http),
                uri = channel.urls[source]
            ))
        if (buffer != JaIptvBuffer.DEFAULT) {
            val loadControl = DefaultLoadControl.Builder()
                .setBufferDurationsMsForStreaming(buffer.minMs, buffer.maxMs, buffer.startupMs, buffer.rebufferMs)
                .setPrioritizeTimeOverSizeThresholdsForStreaming(true)
                .build()
            builder.setLoadControl(loadControl)
        }
        builder.build().apply{
        addAnalyticsListener(analyticsListener)
        setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(),true)
        setHandleAudioBecomingNoisy(true)
        setMediaItem(MediaItem.fromUri(channel.urls[source]));playWhenReady=false;prepare()
    }}
    var exoMuted by remember(player){mutableStateOf(false)}
    var exoControlsVisible by remember(player, fullscreen){mutableStateOf(false)}
    LaunchedEffect(player,exoMuted){player.volume=if(exoMuted)0f else 1f}
    LaunchedEffect(player,frameMatcher,decoderCounters,videoWidth,videoHeight){
        var lastFrames=-1
        while(isActive){
            delay(1000)
            val counters=decoderCounters
            if(fullscreen&&player.isPlaying&&counters!=null&&videoWidth>=480&&videoHeight>=270){
                counters.ensureUpdated()
                val frames=counters.renderedOutputBufferCount
                if(frames>0&&frames!=lastFrames){
                    frameMatcher?.observe(frames,player.currentPosition.coerceAtLeast(0L)/1000.0,videoWidth,videoHeight)
                    lastFrames=frames
                }
            }
        }
    }
    fun reconnect(reason:String,finished:Boolean=false) {
        if(recovery!=null||error!=null)return
        failures[source]++
        if(finished)ended[source]=true
        val target=JaLiveTvRecovery.next(source,failures,ended)
        Log.w("JA_LIVE_TV","RECOVERY channel=${channel.id} source=$source reason=$reason next=$target")
        if(target<0){
            error=if(ended.all{it})"No ongoing live feed is available for this channel. Its listed feeds have ended."
                else "The channel could not reconnect. Try again or choose another channel."
        }else recovery=JaLiveReconnect(target,reason,JaLiveTvRecovery.backoff(failures[source]))
        // stop() preserves playWhenReady. Never repeat a finite clip to simulate live TV.
        player.stop()
    }
    LaunchedEffect(player,recovery,resumed,wantsPlayback){
        val pending=recovery?:return@LaunchedEffect
        if(!resumed||!wantsPlayback)return@LaunchedEffect
        delay(pending.delayMs)
        recovery=null;error=null;source=pending.target;generation++
    }
    DisposableEffect(player,owner){
        reportAttached(true)
        JaMusicService.setVideoActive(true)
        var internalChange=false
        val listener=object:Player.Listener{
            private fun startWhenReady(){
                if(playerReady&&wantsPlayback&&resumed&&recovery==null&&error==null&&!player.playWhenReady){
                    Log.i("JA_IPTV_PLAYER","EXO_START_READY channel=${channel.id} source=$source " +
                        "trackSelection=media3-default single-stream=true")
                    player.playWhenReady=true
                }
            }
            override fun onTracksChanged(tracks:Tracks){
                JaExoAudioLanguage.logTracks(tracks, preferredAudioLanguage, "JA_IPTV_PLAYER", "iptv-native")
                startWhenReady()
            }
            override fun onPlaybackStateChanged(state:Int){
                playerReady=state==Player.STATE_READY
                if(playerReady)startWhenReady()
                if(state==Player.STATE_ENDED&&wantsPlayback)reconnect("PLAYBACK_ENDED",true)
            }
            override fun onIsPlayingChanged(isPlaying:Boolean){if(isPlaying)reportPlaying(channel)}
            override fun onPlayerError(failure:PlaybackException){
                reconnect(if(failure.errorCode==PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW)"BEHIND_LIVE_WINDOW" else failure.errorCodeName)
            }
            override fun onTimelineChanged(timeline:Timeline,reason:Int){
                val manifest=player.currentManifest as? HlsManifest
                if(manifest?.mediaPlaylist?.hasEndTag==true)reconnect("HLS_ENDLIST",true)
                else if(!timeline.isEmpty)Log.i("JA_LIVE_TV","TIMELINE channel=${channel.id} source=$source live=${player.isCurrentMediaItemLive} dynamic=${player.isCurrentMediaItemDynamic}")
            }
            override fun onPlayWhenReadyChanged(playWhenReady:Boolean,reason:Int){
                if(!internalChange&&resumed&&(reason==Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST
                    ||reason==Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY))wantsPlayback=playWhenReady
            }
        }
        val observer=LifecycleEventObserver{_,event->
            internalChange=true
            when(event){
                Lifecycle.Event.ON_PAUSE->{resumed=false;player.pause()}
                Lifecycle.Event.ON_RESUME->{resumed=true;if(wantsPlayback&&recovery==null&&error==null){
                    if(playerReady)player.playWhenReady=true
                }}
                else->Unit
            }
            internalChange=false
        }
        player.addListener(listener);owner.lifecycle.addObserver(observer)
        playerReady=player.playbackState==Player.STATE_READY
        listener.onTracksChanged(player.currentTracks)
        listener.onPlaybackStateChanged(player.playbackState)
        Log.i("JA_LIVE_TV","OPEN channel=${channel.id} source=$source generation=$generation buffer=${buffer.name}")
        onDispose{owner.lifecycle.removeObserver(observer);player.removeListener(listener);player.removeAnalyticsListener(analyticsListener)
            player.release();reportAttached(false);JaMusicService.setVideoActive(false)}
    }
    LaunchedEffect(player){
        var lastPosition=player.currentPosition
        var lastProgress=SystemClock.elapsedRealtime()
        var healthySince=0L
        while(isActive){
            delay(1000)
            val now=SystemClock.elapsedRealtime()
            val position=player.currentPosition
            if(position!=lastPosition||!resumed||!wantsPlayback||player.playbackSuppressionReason!=Player.PLAYBACK_SUPPRESSION_REASON_NONE){
                lastProgress=now;lastPosition=position
            }
            if(player.isPlaying){
                if(healthySince==0L)healthySince=now
                if(now-healthySince>=60000){failures[source]=0;healthySince=now}
            }else healthySince=0L
            if(player.playbackState in listOf(Player.STATE_READY,Player.STATE_BUFFERING)
                &&JaLiveTvRecovery.stalled(resumed,wantsPlayback,
                    player.playbackSuppressionReason!=Player.PLAYBACK_SUPPRESSION_REASON_NONE,recovery!=null,lastProgress,now)){
                reconnect("NO_PROGRESS_30S")
            }
        }
    }
    JaLivePresentation(fullscreen,onClose){
    JaLiveFrameMatcherHost(fullscreen&&matchTvFrameRate,matchTvResolution){frameMatcher=it}
    Box(Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color.Black)){
        AndroidView(factory={PlayerView(it).apply{
            layoutParams=ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.MATCH_PARENT)
            resizeMode=exoResizeMode.toMedia3ResizeMode()
            setBackgroundColor(android.graphics.Color.BLACK)
            setShutterBackgroundColor(android.graphics.Color.BLACK)
            configureJaExoControls(player, controllerEnabled=fullscreen)
            setJaControllerVisibilityListener { exoControlsVisible = it }
            if(fullscreen)requestFocus() else {isFocusable=false;isFocusableInTouchMode=false;descendantFocusability=ViewGroup.FOCUS_BLOCK_DESCENDANTS}
        }},update={view->
            view.configureJaExoControls(player, controllerEnabled=fullscreen)
            view.setJaControllerVisibilityListener { exoControlsVisible = it }
            view.resizeMode=exoResizeMode.toMedia3ResizeMode()
            view.setJaExoAction(R.id.ja_exo_channel_previous,R.drawable.ic_ja_player_channel_previous,
                "Previous channel",visible=fullscreen,
                anchorId=R.id.ja_exo_forward,insertAfterAnchor=true,onClick=onPreviousChannel)
            view.setJaExoAction(R.id.ja_exo_channel_next,R.drawable.ic_ja_player_channel_next,
                "Next channel",visible=fullscreen,
                anchorId=R.id.ja_exo_channel_previous,insertAfterAnchor=true,onClick=onNextChannel)
            view.setJaExoAction(R.id.ja_exo_guide,R.drawable.ic_ja_player_guide,
                "Open guide",visible=fullscreen,onClick=onGuide)
            view.setJaExoAction(R.id.ja_exo_audio,R.drawable.ic_ja_player_audio,"Audio tracks",visible=fullscreen) {
                val audio = view.findViewById<android.view.View>(androidx.media3.ui.R.id.exo_audio_track)
                (audio ?: view.findViewById(androidx.media3.ui.R.id.exo_settings))?.performClick()
            }
            view.setJaExoAction(R.id.ja_exo_mute,
                if(exoMuted)R.drawable.ic_ja_player_volume_off else R.drawable.ic_ja_player_volume,
                if(exoMuted)"Unmute" else "Mute",visible=fullscreen,onClick={exoMuted=!exoMuted})
            view.setJaExoAction(R.id.ja_exo_favorite,
                if(isFavorite)R.drawable.ic_ja_player_favorite_on else R.drawable.ic_ja_player_favorite,
                if(isFavorite)"Remove channel from favorites" else "Add channel to favorites",
                visible=fullscreen,onClick=onFavorite)
            view.setJaExoAction(R.id.ja_exo_fullscreen_exit,R.drawable.ic_ja_player_fullscreen_exit,
                "Exit fullscreen",visible=fullscreen,onClick=onClose)
            view.setJaExoAction(R.id.ja_exo_resize,R.drawable.ic_ja_player_display,
                "Picture size: ${exoResizeMode.label}",visible=fullscreen) { onExoResizeModeSelected(exoResizeMode.next()) }
            view.arrangeJaExoActionsInOrder(listOf(
                androidx.media3.ui.R.id.exo_subtitle,
                R.id.ja_exo_favorite,
                R.id.ja_exo_mute,
                R.id.ja_exo_guide,
                R.id.ja_exo_resize,
                R.id.ja_exo_fullscreen_exit,
                R.id.ja_exo_audio,
                androidx.media3.ui.R.id.exo_settings
            ))
        },modifier=Modifier.fillMaxSize(),onReset=null,onRelease={it.player=null;it.keepScreenOn=false})
        if(fullscreen && exoControlsVisible)JaExoPlayerHeader(channel.name,Modifier.align(Alignment.TopStart))
        if(!fullscreen&&error==null)Box(Modifier.fillMaxSize().clickable(onClick=onFullscreen)
            .semantics{contentDescription="Open ${channel.name} fullscreen"})
        if(recovery!=null)Text("Reconnecting live stream…",color=androidx.compose.ui.graphics.Color.White,
            modifier=Modifier.align(Alignment.TopCenter).background(androidx.compose.ui.graphics.Color(0xCC202832)).padding(12.dp))
        if(!fullscreen&&error!=null)Box(Modifier.fillMaxSize().background(Color(0xDD202832)).clickable(onClick=onRetry),contentAlignment=Alignment.Center){
            Text("Channel unavailable · Retry",Modifier.padding(6.dp),color=Color.White,fontSize=12.sp,textAlign=TextAlign.Center)
        }
        if(fullscreen)error?.let{message->Column(Modifier.align(Alignment.Center).background(androidx.compose.ui.graphics.Color(0xDD202832)).padding(20.dp),horizontalAlignment=Alignment.CenterHorizontally){
            Text(message,color=androidx.compose.ui.graphics.Color.White)
            TvFocusButton(onClick=onRetry){Text("Refresh sources and retry")}
            TvFocusButton(onClick=onClose){Text("Back to channels")}
        }}
    }
}
}
