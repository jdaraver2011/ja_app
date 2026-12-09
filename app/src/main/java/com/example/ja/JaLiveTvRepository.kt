package com.example.ja

import android.content.Context
import android.text.Html
import android.util.Log
import android.util.Xml
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Request
import okhttp3.Response
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.TimeUnit
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
import java.util.Locale
import java.util.zip.GZIPInputStream

@androidx.compose.runtime.Immutable
internal data class JaLiveChannel(val id:String,val name:String,val logo:String,val urls:List<String>,
    val headers:Map<String,Map<String,String>> = emptyMap(),val categories:Set<String> = emptySet(),
    val embeddedPlayerUrl: String? = null, val xmlTvGuideId: String? = null,
    val embeddedPlayerFallbackUrls: List<String> = emptyList())
@androidx.compose.runtime.Immutable
internal data class JaLiveProgram(val channel:String,val start:Long,val end:Long,val title:String)
@androidx.compose.runtime.Immutable
internal data class JaLiveChannels(val channels:List<JaLiveChannel>,val saved:Boolean,val verifiedAt:String,val categoriesAvailable:Boolean=false)
internal data class JaLiveGuide(val programs:List<JaLiveProgram>,val fetched:Long,val saved:Boolean) {
    // Constructed on Dispatchers.IO; re-entering the screen does not regroup the entire EPG on Main.
    val byChannel:Map<String,List<JaLiveProgram>> = programs.groupBy{it.channel}
}

internal class JaLiveTvRepository(private val context:Context) {
    private companion object {
        val catalogLock=Mutex()
        val guideLock=Mutex()
    }
    @Volatile private var memoryCatalog:Pair<JaLiveChannels,Long>?=null
    @Volatile private var memoryGuide:Pair<String,JaLiveGuide>?=null
    private val root=File(context.cacheDir,"live-tv").apply{mkdirs()}
    private val client=OkHttpClient.Builder().connectTimeout(10,TimeUnit.SECONDS).readTimeout(30,TimeUnit.SECONDS)
        .callTimeout(120,TimeUnit.SECONDS).build()
    private val idleProbeClient by lazy {
        client.newBuilder().followRedirects(false).followSslRedirects(false)
            .callTimeout(5, TimeUnit.SECONDS).build()
    }
    private enum class ProbeResult { REACHABLE, MISSING, UNKNOWN }
    private data class RecentProbe(val result: ProbeResult, val expiresAt: Long)
    private val idleProbes = ConcurrentHashMap<String, RecentProbe>()
    private fun request(url:String)=Request.Builder().url(url).header("User-Agent","JA/2.4.6 (https://github.com/jdaraver2011/ja_app)").build()
    private fun text(url:String,limit:Long,timeoutSeconds:Long=120):String = client.newCall(request(url)).also{it.timeout().timeout(timeoutSeconds,TimeUnit.SECONDS)}.execute().use { r ->
        if(!r.isSuccessful)throw IOException("HTTP ${r.code}")
        val body=r.body?:throw IOException("Empty response")
        LimitedInput(body.byteStream(),limit).bufferedReader().use{it.readText()}
    }
    suspend fun channels(force:Boolean=false,onCached:suspend(JaLiveChannels)->Unit={}):JaLiveChannels = withContext(Dispatchers.IO) { catalogLock.withLock {
        val now=System.currentTimeMillis()
        val zone=ZoneId.systemDefault()
        val localDate=Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val todaySix=localDate.atTime(6,0).atZone(zone).toInstant().toEpochMilli()
        val file=File(root,"direct-catalog.json")
        val legacy=File(root,"verified-us.json")
        val cachedRecord=sequenceOf(file,legacy).mapNotNull{candidate->
            val modified=candidate.lastModified()
            if(modified<=0L)null else runCatching {
                candidate to (memoryCatalog?.takeIf{candidate==file&&it.second==modified}?.first
                    ?:parseCatalog(candidate.readText(),false))
            }.getOrNull()
        }.firstOrNull()
        val cachedFile=cachedRecord?.first
        val cached=cachedRecord?.second
        val cachedAt=cachedFile?.lastModified()?:0L
        // The prior cache came from a remotely checked catalog; fetch the new direct sources once after upgrade.
        val due=cached==null||cachedFile!=file||refreshDueAfterSix(cachedAt,now)
        val prefs=context.getSharedPreferences("ja_live_tv_refresh",Context.MODE_PRIVATE)
        val attemptedToday=prefs.getString("automatic_attempt_date","")==localDate.toString()
        // Refresh once per day after source listings or source-group rules change.
        val sourceGroupsUpgradeDue=cached!=null&&prefs.getInt("source_groups_schema",0)<6&&
            prefs.getString("source_groups_upgrade_attempt_date","")!=localDate.toString()
        val shouldRefresh=force||sourceGroupsUpgradeDue||(due&&!attemptedToday)
        if(cached!=null&&!shouldRefresh)return@withContext cached.also{memoryCatalog=it to cachedAt}
        if(cached==null&&!shouldRefresh)throw IOException("No catalog cache is available; automatic refresh was already attempted today")
        if(cached!=null)withContext(Dispatchers.Main){onCached(cached)}
        if(sourceGroupsUpgradeDue)prefs.edit().putString("source_groups_upgrade_attempt_date",localDate.toString()).apply()
        // Record the daily attempt before starting the request so failed network calls do not repeat on every app open.
        // A first install can fetch before 6:00 AM and still counts as today's automatic attempt.
        // A manual refresh after 6:00 AM also counts as today's attempt.
        if(!force || now>=todaySix)prefs.edit().putString("automatic_attempt_date",localDate.toString()).apply()
        try {
            val raw=downloadDirectCatalog()
            val parsed=parseCatalog(raw,false)
            write(file,raw);prefs.edit().putInt("source_groups_schema",6).remove("source_groups_upgrade_attempt_date").apply()
            memoryCatalog=parsed to file.lastModified();parsed
        }catch(e:CancellationException){throw e}catch(e:Exception){
            cached?.copy(saved=true)?.also{memoryCatalog=it to cachedAt}?:throw e
        }
    }}
    private fun refreshDueAfterSix(lastDownload:Long,now:Long):Boolean {
        val zone=ZoneId.systemDefault()
        val todaySix=Instant.ofEpochMilli(now).atZone(zone).toLocalDate().atTime(6,0).atZone(zone).toInstant().toEpochMilli()
        return lastDownload<=0L||(now>=todaySix&&lastDownload<todaySix)
    }
    private data class M3uEntry(val id:String,val name:String,val logo:String,val groups:String,val url:String)
    private data class M3uSource(val id:String,val category:String,val sourceCategory:String,val url:String)
    private data class NtvSourceChannel(
        val id:String, val name:String, val logo:String, val server:String, val code:String
    )
    private suspend fun downloadDirectCatalog():String = supervisorScope {
        val sources=listOf(
            M3uSource("us","country-us","source-iptv-org","https://iptv-org.github.io/iptv/countries/us.m3u"),
            M3uSource("uk","country-uk","source-iptv-org","https://iptv-org.github.io/iptv/countries/uk.m3u"),
        )
        val results=sources.map{source->async {
            try{source to downloadSource(source)}
            catch(e:CancellationException){throw e}
            catch(e:Exception){Log.w("JA_LIVE_TV","CATALOG_SOURCE_FAILED source=${source.id} error=${e.message}",e);null}
        }}.awaitAll()
        val loaded=results.filterNotNull().map{it.second}
        val ntvChannels=try{downloadNtvChannels()}catch(e:CancellationException){throw e}catch(e:Exception){
            Log.w("JA_LIVE_TV","NTV_CATALOG_FAILED usingCached=true error=${e.message}")
            runCatching{parseCatalog(File(root,"direct-catalog.json").readText(),true).channels
                .filter{it.categories.contains("source-ntv")}}
                .getOrDefault(emptyList())
        }
        val ntvEvents=try{downloadNtvEvents()}catch(e:CancellationException){throw e}catch(e:Exception){
            Log.w("JA_LIVE_TV","NTV_EVENTS_FAILED usingCached=true error=${e.message}")
            runCatching{parseCatalog(File(root,"direct-catalog.json").readText(),true).channels
                .filter{it.categories.contains("source-ntv")&&it.categories.contains("ntv-sport-all")}}
                .getOrDefault(emptyList())
        }
        val daddyLiveChannels=try{downloadDaddyLiveChannels()}catch(e:CancellationException){throw e}catch(e:Exception){
            Log.w("JA_LIVE_TV","DADDYLIVE_CATALOG_FAILED usingCached=true error=${e.message}",e)
            runCatching{parseCatalog(File(root,"direct-catalog.json").readText(),true).channels
                .filter{"source-daddylive" in it.categories}}
                .getOrDefault(emptyList())
        }
        val mergedDaddyLive=mergeCuratedDaddyLive(daddyLiveChannels)
        val channels=dedupeNtvAdultOnlyChannels(mergeM3uChannels(loaded)+ntvChannels+ntvEvents+mergedDaddyLive)
        if(channels.isEmpty())throw IOException("No live TV sources could be loaded")
        val nflChannels=channels.count{"source-ntv" in it.categories&&"ntv-sport-nfl" in it.categories}
        val nflGames=ntvEvents.count{"ntv-sport-nfl" in it.categories}
        val nflNetwork=ntvChannels.count{it.name.contains("NFL Network",ignoreCase=true)}
        val ncaafChannels=channels.count{"source-ntv" in it.categories&&"ntv-sport-ncaaf" in it.categories}
        val ncaafGames=ntvEvents.count{"ntv-sport-ncaaf" in it.categories}
        Log.i("JA_LIVE_TV","NTV_SPORT_GROUPS_COMPILED nflChannels=$nflChannels nflGames=$nflGames " +
            "nflNetworkFeeds=$nflNetwork ncaafChannels=$ncaafChannels ncaafGames=$ncaafGames")
        Log.i("JA_LIVE_TV", "DADDYLIVE_CATALOG_READY channels=${mergedDaddyLive.size} " +
            "active=${daddyLiveChannels.size} curated=${curatedDaddyLiveChannels().size}")
        val failed=sources.filterIndexed{index,_->results[index]==null}.joinToString(","){it.id}
        if(failed.isNotBlank())Log.w("JA_LIVE_TV","CATALOG_PARTIAL sources=${loaded.size} failed=$failed channels=${channels.size}")
        catalogJson(channels)
    }
    private fun downloadNtvChannels():List<JaLiveChannel> {
        val domains=listOf("ntv.cx","ntv.st","ntvs.cx","ntvstream.cx")
        val channels=mutableListOf<NtvSourceChannel>()
        var offset=0
        var selectedHost:String?=null
        while(offset<5000){
            var response:JSONObject?=null
            var responseHost:String?=null
            val hosts=(listOfNotNull(selectedHost)+domains).distinct()
            for(host in hosts){
                try{
                    val url="https://$host/api/get-channels?limit=100&offset=$offset"
                    val json=JSONObject(text(url,2_000_000,20))
                    if(!json.optBoolean("success")||!json.has("channels"))throw IOException("Invalid channel API response")
                    response=json;responseHost=host;break
                }catch(e:CancellationException){throw e}
                catch(e:Exception){Log.w("JA_LIVE_TV","NTV_CATALOG_HOST_FAILED host=$host offset=$offset error=${e.message}")}
            }
            val page=response?:throw IOException("NTV channel API unavailable on all configured domains")
            selectedHost=responseHost
            val entries=page.getJSONArray("channels")
            if(entries.length()==0)break
            for(index in 0 until entries.length()){
                val entry=entries.optJSONObject(index)?:continue
                val id=entry.optString("channel_id").trim()
                val name=entry.optString("channel_name").trim()
                val server=entry.optString("server").trim().lowercase(Locale.ROOT)
                if(id.isBlank()||name.isBlank())continue
                channels+=NtvSourceChannel(id,name,entry.optString("channel_image"),server,entry.optString("channel_code"))
            }
            offset+=entries.length()
            if(!page.optBoolean("has_more")||offset>=page.optInt("total",offset))break
        }
        if(channels.isEmpty())throw IOException("NTV channel API returned no channels")
        val primary=selectedHost?:domains.first()
        val playerHosts=(listOf(primary)+domains.filterNot{it==primary}).distinct()
        Log.i("JA_LIVE_TV","NTV_CATALOG_READY channels=${channels.size} host=$primary mirrors=${domains.size-1}")
        return channels.distinctBy{it.id}.map{channel->
            val urls=playerHosts.map{host->ntvChannelUrl(host,channel)}
            val categories=mutableSetOf("source-ntv","ntv-channel")
            if(JaLiveTvRules.isNtvAdultOnly(channel.name,emptySet()))categories+="ntv-adult-only"
            else {
                categories+=ntvServerCategory(channel.server)
                val sportTags=ntvSportCategories("",channel.name)
                categories+=sportTags
                if("ntv-sport-nfl" in sportTags)categories+="ntv-sport-all"
            }
            JaLiveChannel(
                id="ntv:${channel.id}",name=channel.name,logo=channel.logo,urls=emptyList(),
                categories=categories,
                embeddedPlayerUrl=urls.first(),embeddedPlayerFallbackUrls=urls.drop(1)
            )
        }
    }
    private fun ntvServerCategory(server:String):String=when(server.lowercase(Locale.ROOT)){
        "cdnlive","titan"->"ntv-server-titan"
        "hesgoales","falcon"->"ntv-server-falcon"
        "scorpion"->"ntv-server-scorpion"
        "raptor"->"ntv-server-raptor"
        "dlhd","phoenix"->"ntv-server-phoenix"
        else->"ntv-server-other"
    }
    private fun ntvChannelUrl(host:String,channel:NtvSourceChannel):String {
        val encodedId=java.net.URLEncoder.encode(channel.id,"UTF-8")
        val path=when(channel.server){
            "cdnlive"->{
                val slug=channel.name.trim().replace(Regex("\\s+"),"-").replace(Regex("[^A-Za-z0-9-]"),"")
                "/channel/titan/$slug?code=${java.net.URLEncoder.encode(channel.code.ifBlank{"us"},"UTF-8")}"
            }
            "scorpion"->"/channel/scorpion/${java.net.URLEncoder.encode(channel.name,"UTF-8")}"
            "hesgoales"->{
                val slug=channel.name.trim().replace(Regex("\\s+"),"-").replace(Regex("[^A-Za-z0-9-]"),"")
                "/channel/falcon/$slug"
            }
            "dlhd","phoenix"->"/channel/phoenix/$encodedId"
            "raptor"->"/channel/raptor/$encodedId"
            "titan"->"/channel/titan/$encodedId"
            "falcon"->"/channel/falcon/$encodedId"
            else->"/channel/${channel.server.ifBlank { "phoenix" }}/$encodedId"
        }
        return "https://$host$path"
    }
    private fun downloadNtvEvents():List<JaLiveChannel> {
        val domains=listOf("ntv.cx","ntv.st","ntvs.cx","ntvstream.cx")
        var response:JSONObject?=null
        var selectedHost:String?=null
        for(host in domains){
            try{
                // NTV's matches response omits `server` on many events. Keep the requested
                // Raptor page context so these event links resolve through /watch/raptor/.
                val json=JSONObject(text("https://$host/api/get-matches?server=raptor&type=both",12_000_000,25))
                if(!json.optBoolean("success"))throw IOException("Invalid event API response")
                response=json;selectedHost=host;break
            }catch(e:CancellationException){throw e}
            catch(e:Exception){Log.w("JA_LIVE_TV","NTV_EVENTS_HOST_FAILED host=$host error=${e.message}")}
        }
        val data=response?:throw IOException("NTV events API unavailable on all configured domains")
        val liveIds=mutableSetOf<String>()
        data.optJSONArray("live")?.let{rows->for(index in 0 until rows.length()){
            rows.optJSONObject(index)?.optString("id")?.trim()?.takeIf{it.isNotBlank()}?.let(liveIds::add)
        }}
        val entries=JSONArray().apply{
            listOfNotNull(data.optJSONArray("live"),data.optJSONArray("all")).forEach{rows->
                for(index in 0 until rows.length())rows.optJSONObject(index)?.let{entry->put(entry)}
            }
        }
        val mirrorHosts=(listOf(selectedHost?:domains.first())+domains.filterNot{it==selectedHost}).distinct()
        val seen=mutableSetOf<String>()
        val result=mutableListOf<JaLiveChannel>()
        for(index in 0 until entries.length()){
            val event=entries.optJSONObject(index)?:continue
            val id=event.optString("id").trim()
            val title=event.optString("title").trim()
            if(id.isBlank()||title.isBlank()||!seen.add(id))continue
            val category=event.optString("category").lowercase(Locale.ROOT)
            val sportTags=ntvSportCategories(category,title)
            val sources=event.optJSONArray("sources")?:continue
            if(sources.length()==0)continue
            val server=event.optString("server").ifBlank{"raptor"}
            val watchServer=when(server.lowercase(Locale.ROOT)){
                "cdnlive"->"titan";"hesgoales"->"falcon";"dlhd"->"phoenix";else->server.lowercase(Locale.ROOT)
            }
            val urls=mirrorHosts.flatMap{host->(0 until sources.length()).map{sourceIndex->
                "https://$host/watch/$watchServer/$id?source=$sourceIndex"
            }}.distinct()
            val categories=mutableSetOf("source-ntv",ntvServerCategory(server),"ntv-sport-all")
            categories+=sportTags
            val eventIsLive=id in liveIds||event.optString("status").equals("live",ignoreCase=true)
            if(server.equals("raptor",ignoreCase=true)){
                if(eventIsLive)categories+="ntv-raptor-live-now"
                if(JaLiveTvRules.isAmericanFootballEvent(category,title))categories+="ntv-raptor-american-football"
                if(JaLiveTvRules.isBasketballEvent(category,title))categories+="ntv-raptor-basketball"
            }
            result+=JaLiveChannel(
                id="ntv-event:$id",name=title,logo=event.optString("poster"),urls=emptyList(),
                categories=categories,
                embeddedPlayerUrl=urls.first(),
                embeddedPlayerFallbackUrls=urls.drop(1)
            )
        }
        val raptorEvents=result.filter{"ntv-server-raptor" in it.categories}
        Log.i("JA_LIVE_TV","NTV_EVENTS_READY events=${result.size} raptor=${raptorEvents.size} " +
            "liveNow=${raptorEvents.count{"ntv-raptor-live-now" in it.categories}} " +
            "americanFootball=${raptorEvents.count{"ntv-raptor-american-football" in it.categories}} " +
            "basketball=${raptorEvents.count{"ntv-raptor-basketball" in it.categories}} host=${selectedHost?:"none"}")
        return result
    }
    private fun ntvSportCategories(category:String,title:String):Set<String> {
        val text="$category $title".lowercase(Locale.ROOT)
        val tags=mutableSetOf<String>()
        fun has(vararg words:String)=words.any{text.contains(it)}
        val isNfl=Regex("\\bnfl\\b").containsMatchIn(text)||JaLiveTvRules.isNflChannelName(text)
        if(JaLiveTvRules.isSoccerEvent(category,title))tags+="ntv-sport-soccer"
        if(isNfl)tags+="ntv-sport-nfl"
        if(has("ncaa","college football","college basketball","ncaaf","ncaab"))tags+="ntv-sport-ncaa"
        if(JaLiveTvRules.isNcaafEvent(category,title))tags+="ntv-sport-ncaaf"
        if(JaLiveTvRules.isBasketballEvent(category,title))tags+="ntv-sport-basketball"
        if(has("golf","pga","lpga","liv golf"))tags+="ntv-sport-golf"
        if(has("motorsport","motor sport","formula 1","formula one","f1","nascar","indycar","motogp","racing"))tags+="ntv-sport-motorsport"
        if(Regex("\\bufc\\b").containsMatchIn(text))tags+="ntv-sport-ufc"
        if(Regex("\\bwwe\\b").containsMatchIn(text))tags+="ntv-sport-wwe"
        if(has("mma","mixed martial"))tags+="ntv-sport-mma"
        if(has("badminton"))tags+="ntv-sport-badminton"
        if(has("baseball","mlb","world series")){
            tags+="ntv-sport-baseball"
            if(has("mlb","usa","united states","american league","national league"))tags+="ntv-sport-baseball-usa"
        }
        if(isNfl)tags+="ntv-nfl-usa"
        if(has("nba","wnba","united states","usa" )&&has("basketball","nba","wnba"))tags+="ntv-basketball-usa"
        return tags
    }
    private fun downloadSource(source:M3uSource):List<JaLiveChannel> {
        return parseM3u(text(source.url,30_000_000,120),source)
    }
    private fun downloadDaddyLiveChannels():List<JaLiveChannel> {
        val directoryUrl="https://thedaddy.li/24-7-channels.php"
        val response=client.newCall(Request.Builder().url(directoryUrl)
            .header("User-Agent","Mozilla/5.0 (Linux; Android 10; Android TV) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36")
            .header("Referer","https://thedaddy.li/")
            .header("Accept","text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .build()).execute()
        val (html,baseUrl)=response.use { r ->
            if(!r.isSuccessful)throw IOException("DaddyLive directory HTTP ${r.code}")
            val body=r.body?:throw IOException("DaddyLive directory returned an empty response")
            val finalUrl=r.request.url
            val defaultPort=if(finalUrl.isHttps)443 else 80
            val pageBase="${finalUrl.scheme}://${finalUrl.host}"+
                if(finalUrl.port!=defaultPort)":${finalUrl.port}" else ""
            LimitedInput(body.byteStream(),10_000_000).bufferedReader(Charsets.UTF_8).use{it.readText()} to pageBase
        }
        val anchors=Regex("(?is)<a\\b([^>]*)>(.*?)</a\\s*>")
        val titlePattern=Regex("""(?is)<(?:div|span|strong)[^>]*class\s*=\s*['"][^'"]*\bcard__title\b[^'"]*['"][^>]*>(.*?)</(?:div|span|strong)\s*>""")
        val channels=linkedMapOf<String,JaLiveChannel>()
        for(match in anchors.findAll(html)){
            val attributes=match.groups[1]?.value.orEmpty()
            val href=htmlAttribute(attributes,"href")
            if(!href.contains("watch.php",ignoreCase=true))continue
            val id=android.net.Uri.parse(href).getQueryParameter("id")?.trim().orEmpty()
            if(id.isBlank()||id.length>40||!id.matches(Regex("[A-Za-z0-9_-]+")))continue
            val contents=match.groups[2]?.value.orEmpty()
            val titleHtml=titlePattern.find(contents)?.groups?.get(1)?.value
            val fallbackText=contents.replace(Regex("(?is)<script\\b.*?</script>")," ")
                .replace(Regex("(?is)<style\\b.*?</style>")," ").replace(Regex("(?s)<[^>]+>")," ")
            val name=decodeHtml(titleHtml?:fallbackText).replace(Regex("\\s+")," ").trim()
            if(name.isBlank()||name.equals(id,true))continue
            val imageTag=Regex("(?is)<img\\b([^>]*)>").find(contents)?.groups?.get(1)?.value
            val imagePath=imageTag?.let{htmlAttribute(it,"src").ifBlank{htmlAttribute(it,"data-src")}}.orEmpty()
            val logo=if(imagePath.isBlank())"" else runCatching {
                java.net.URL(java.net.URL(baseUrl+"/"),imagePath).toString().takeIf{webUrl(it)}.orEmpty()
            }.getOrDefault("")
            val categories=mutableSetOf("source-daddylive")
            val embedded="${baseUrl}/stream/stream-${android.net.Uri.encode(id)}.php"
            channels.putIfAbsent(id,JaLiveChannel(
                id="daddylive:$id",name=name,logo=logo,urls=emptyList(),categories=categories,
                embeddedPlayerUrl=embedded
            ))
        }
        if(channels.isEmpty())throw IOException("DaddyLive directory contained no recognizable channel cards")
        val result=channels.values.sortedBy{it.name.lowercase(Locale.ROOT)}
        Log.i("JA_LIVE_TV","DADDYLIVE_DIRECTORY_DOWNLOADED channels=${result.size} host=${java.net.URL(baseUrl).host}")
        return result
    }
    private fun decodeHtml(value:String):String=Html.fromHtml(value,Html.FROM_HTML_MODE_LEGACY).toString().trim()
    private fun htmlAttribute(tag:String,name:String):String {
        val pattern=Regex("""(?i)(?:^|\s)${Regex.escape(name)}\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""")
        val match=pattern.find(tag)?:return ""
        return decodeHtml(match.groups[1]?.value?:match.groups[2]?.value?:match.groups[3]?.value.orEmpty())
    }
    private fun parseM3u(raw:String,source:M3uSource):List<JaLiveChannel> {
        if(!raw.trimStart().startsWith("#EXTM3U"))throw IOException("${source.id.uppercase(Locale.ROOT)} playlist was not valid M3U")
        val rows=mutableListOf<M3uEntry>();var current:Triple<String,String,String>?=null
        for(rawLine in raw.lineSequence()){
            val line=rawLine.trim();if(line.isEmpty())continue
            if(line.startsWith("#EXTINF:",true)){
                val comma=line.lastIndexOf(',')
                val name=if(comma>=0)decodeHtml(line.substring(comma+1)) else htmlAttribute(line,"tvg-name")
                current=Triple(htmlAttribute(line,"tvg-id"),name,htmlAttribute(line,"tvg-logo")+"\u0000"+htmlAttribute(line,"group-title"))
            }else if(current!=null&&!line.startsWith("#")){
                if(webUrl(line)){
                    val bits=current!!;val metadata=bits.third.split('\u0000',limit=2)
                    rows.add(M3uEntry(bits.first,bits.second,metadata[0],metadata.getOrElse(1){""},line))
                }
                current=null
            }
        }
        if(rows.isEmpty())throw IOException("${source.id.uppercase(Locale.ROOT)} playlist contained no channels")
        val merged=linkedMapOf<String,JaLiveChannel>()
        for(row in rows){
            val name=row.name.ifBlank{row.id.ifBlank{"Unnamed channel"}}
            val tvgId=row.id.trim()
            val key=if(tvgId.isNotBlank())"id:${tvgId.lowercase(Locale.ROOT)}"
                else "${source.id}:name:${slug(name)}"
            val stableId=if(tvgId.isNotBlank())tvgId else "${source.id}-${slug(name)}"
            val groups=row.groups.split(Regex("[|;]" )).map{slug(decodeHtml(it))}.filter{it.isNotBlank()
                &&it !in setOf("us","usa","united-states","uk","gb","united-kingdom")}
            val categories=(groups+source.category+source.sourceCategory).toSet()
            val old=merged[key]
            merged[key]=if(old==null)JaLiveChannel(stableId,name,row.logo,listOf(row.url),categories=categories)
                else old.copy(name=old.name.ifBlank{ name },logo=old.logo.ifBlank{row.logo},urls=(old.urls+row.url).distinct(),categories=old.categories+categories)
        }
        return merged.values.toList()
    }
    private fun slug(value:String):String=value.trim().lowercase(Locale.ROOT).replace("&"," and ")
        .replace(Regex("[^a-z0-9]+"),"-").trim('-')
    private fun mergeM3uChannels(feeds:List<List<JaLiveChannel>>):List<JaLiveChannel> = feeds.flatten()
        .groupBy{it.id}.values.map{same->
            same.drop(1).fold(same.first()){base,next->base.copy(urls=(base.urls+next.urls).distinct(),
                categories=base.categories+next.categories,logo=base.logo.ifBlank{next.logo})}
        }.sortedBy{it.name.lowercase(Locale.ROOT)}
    private fun curatedDaddyLiveChannels():List<JaLiveChannel> = jaDaddyLiveUsPilot.map {
        it.copy(categories=it.categories+"source-daddylive")
    }
    private fun mergeCuratedDaddyLive(channels:List<JaLiveChannel>):List<JaLiveChannel> {
        val curated=curatedDaddyLiveChannels()
        val merged=if(curated.isEmpty())channels else {
            val ids=curated.mapTo(HashSet()){it.id}
            val byId=channels.associateBy{it.id}
            val curatedChannels=curated.map{item->
                val cached=byId[item.id]?:return@map item
                cached.copy(
                    logo=cached.logo.ifBlank{item.logo},
                    urls=(cached.urls+item.urls).distinct(),
                    headers=cached.headers+item.headers,
                    categories=cached.categories+item.categories,
                    embeddedPlayerUrl=cached.embeddedPlayerUrl?:item.embeddedPlayerUrl,
                    xmlTvGuideId=cached.xmlTvGuideId?:item.xmlTvGuideId,
                    embeddedPlayerFallbackUrls=(cached.embeddedPlayerFallbackUrls+item.embeddedPlayerFallbackUrls).distinct()
                )
            }
            (channels.filterNot{it.id in ids}+curatedChannels).distinctBy{it.id}
        }
        var movedAdultChannels=0
        val normalized=merged.map{channel->
            if("source-daddylive" !in channel.categories||
                !JaLiveTvRules.isNtvAdultOnly(channel.name,channel.categories)) return@map channel
            movedAdultChannels++
            val categories=channel.categories.toMutableSet().apply {
                remove("source-daddylive")
                removeAll{it.equals("18-plus",true)||it.equals("adult",true)||it.equals("adult-only",true)||
                    it.startsWith("18-plus-",true)||it.startsWith("adult-only-",true)}
                add("source-ntv")
                add("ntv-adult-only")
            }
            channel.copy(categories=categories)
        }.sortedBy{it.name.lowercase(Locale.ROOT)}
        if(movedAdultChannels>0)Log.i("JA_LIVE_TV","DADDYLIVE_ADULT_CHANNELS_MOVED_TO_NTV count=$movedAdultChannels")
        return normalized
    }
    /** DaddyLive adult entries are surfaced in NTV's protected group, where NTV may already list the same channels. */
    private fun dedupeNtvAdultOnlyChannels(channels:List<JaLiveChannel>):List<JaLiveChannel> {
        fun key(channel:JaLiveChannel)=channel.name.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]+"),"")
        val nativeAdultNames=channels.asSequence()
            .filter{"source-ntv" in it.categories&&"ntv-adult-only" in it.categories&&it.id.startsWith("ntv:")}
            .map(::key).filter{it.isNotBlank()}.toSet()
        var duplicates=0
        val result=channels.filter{channel->
            val movedAdultCopy="source-ntv" in channel.categories&&"ntv-adult-only" in channel.categories&&
                channel.id.startsWith("daddylive:")&&key(channel) in nativeAdultNames
            if(movedAdultCopy)duplicates++
            !movedAdultCopy
        }
        if(duplicates>0)Log.i("JA_LIVE_TV","NTV_ADULT_DUPLICATES_COLLAPSED count=$duplicates")
        return result
    }
    private fun catalogJson(channels:List<JaLiveChannel>):String {
        val entries=JSONArray();val counts=JSONObject()
        for(channel in channels){
            val streams=JSONArray();channel.urls.forEach{streams.put(JSONObject().put("url",it))}
            val groups=JSONArray();channel.categories.sorted().forEach{groups.put(it);counts.put(it,counts.optInt(it)+1)}
            entries.put(JSONObject().put("id",channel.id).put("name",channel.name).put("logo",channel.logo)
                .put("categories",groups).put("streams",streams)
                .put("embeddedPlayerUrl",channel.embeddedPlayerUrl)
                .put("xmlTvGuideId",channel.xmlTvGuideId)
                .put("embeddedPlayerFallbackUrls",JSONArray(channel.embeddedPlayerFallbackUrls)))
        }
        return JSONObject().put("schema",1).put("generatedAt",Instant.now().toString()).put("channels",entries)
            .put("counts",JSONObject().put("categories",counts)).toString()
    }
    private fun parseCatalog(raw:String,saved:Boolean):JaLiveChannels {
        val doc=JSONObject(raw)
        require(doc.getInt("schema")==1)
        val verified=doc.getString("generatedAt")
        val stamp=java.time.Instant.parse(verified).toEpochMilli()
        require(stamp>0&&stamp<=System.currentTimeMillis()+300_000)
        val entries=doc.getJSONArray("channels")
        require(entries.length() in 1..10000)
        val parsedChannels=(0 until entries.length()).map{entries.getJSONObject(it)}.mapNotNull{c ->
            val streams=c.getJSONArray("streams")
            val headers=mutableMapOf<String,Map<String,String>>()
            val urls=(0 until streams.length()).map{streams.getJSONObject(it)}.mapNotNull{stream ->
                val url=stream.optString("url")
                if(!webUrl(url))null else {
                    val h=mutableMapOf<String,String>()
                    stream.optString("userAgent").takeIf{it.isNotBlank()&&!it.contains('\n')&&!it.contains('\r')}?.let{h["User-Agent"]=it}
                    stream.optString("referrer").takeIf{webUrl(it)}?.let{h["Referer"]=it}
                    headers[url]=h;url
                }
            }.distinct()
            val groups=c.optJSONArray("categories")
            val categories=if(groups==null)mutableSetOf<String>() else (0 until groups.length()).map{groups.optString(it)}.filter{it.isNotBlank()}.toMutableSet()
            val embeddedUrl=c.optString("embeddedPlayerUrl").takeIf{webUrl(it)}
            val fallbackArray=c.optJSONArray("embeddedPlayerFallbackUrls")
            val embeddedFallbacks=if(fallbackArray==null)emptyList() else (0 until fallbackArray.length())
                .map{fallbackArray.optString(it)}.filter{webUrl(it)}.distinct()
            // Older cached catalogs were US-only and did not carry an explicit source-country tag.
            if(categories.any{it.startsWith("ntv-")}||c.optString("id").startsWith("ntv:" )||c.optString("id").startsWith("ntv-event:")){
                categories.add("source-ntv")
                if(c.optString("id").startsWith("ntv-event:"))categories.add("ntv-sport-all")
            }
            if("source-ntv" in categories&&JaLiveTvRules.isNtvAdultOnly(c.optString("name"),categories)){
                categories.removeAll{it.startsWith("ntv-server-")||it.startsWith("ntv-sport-")||it in setOf("ntv-nfl-usa","ntv-basketball-usa","ntv-sport-baseball-usa")}
                categories.removeAll{it.equals("18-plus",true)||it.equals("adult",true)||it.equals("adult-only",true)||it.startsWith("18-plus-")||it.startsWith("adult-only-")}
                categories.add("ntv-adult-only")
            }
            if("country-us" !in categories&&"country-uk" !in categories&&"test" !in categories&&"source-ntv" !in categories)categories.add("country-us")
            if((urls.isEmpty()&&embeddedUrl==null)||("test" in categories&&"country-us" !in categories&&"country-uk" !in categories))null
            else JaLiveChannel(c.getString("id"),c.getString("name"),c.optString("logo"),urls,headers,categories,
                embeddedPlayerUrl=embeddedUrl,xmlTvGuideId=c.optString("xmlTvGuideId").takeIf{it.isNotBlank()},
                embeddedPlayerFallbackUrls=embeddedFallbacks)
        }.distinctBy{it.id}.sortedBy{it.name.lowercase()}
        val channels=dedupeNtvAdultOnlyChannels(mergeCuratedDaddyLive(parsedChannels))
        require(channels.isNotEmpty())
        return JaLiveChannels(channels,saved,verified,doc.optJSONObject("counts")?.has("categories")==true)
    }
    suspend fun playbackChannel(channel:JaLiveChannel,force:Boolean=false):JaLiveChannel {
        val resolved=if(!force)memoryCatalog?.first?.channels?.firstOrNull{it.id==channel.id}
            ?:channels(false).channels.firstOrNull{it.id==channel.id}?:throw IOException("Channel no longer verified live")
        else channels(true).channels.firstOrNull{it.id==channel.id}?:throw IOException("Channel no longer verified live")
        val now=android.os.SystemClock.elapsedRealtime()
        val urls=resolved.urls.sortedBy { url ->
            idleProbes[url]?.let { it.result == ProbeResult.MISSING && it.expiresAt > now } == true
        }
        return resolved.copy(urls=urls)
    }

    /** Check a small rotation of native HLS sources, without opening players or hiding channels. */
    suspend fun checkIdleSources(channels: List<JaLiveChannel>) {
        val now = android.os.SystemClock.elapsedRealtime()
        val sources = channels.asSequence().filter { it.embeddedPlayerUrl == null }
            .flatMap { channel -> channel.urls.asSequence().map { channel to it } }
            .filter { (_, url) ->
                val parsed = url.toHttpUrlOrNull()
                parsed?.isHttps == true && parsed.encodedPath.endsWith(".m3u8", ignoreCase = true) &&
                    (idleProbes[url]?.expiresAt ?: 0) <= now
            }.distinctBy { it.second }.take(2).toList()
        for ((channel, url) in sources) {
            currentCoroutineContext().ensureActive()
            val builder = request(url).newBuilder()
            channel.headers[url].orEmpty().forEach { (name, value) -> builder.header(name, value) }
            val result = probeHls(builder.header("Range", "bytes=0-4095").build())
            val ttl = if (result == ProbeResult.UNKNOWN) 30 * 60_000L else 6 * 60 * 60_000L
            idleProbes[url] = RecentProbe(result, android.os.SystemClock.elapsedRealtime() + ttl)
            Log.i("JA_LIVE_TV", "IDLE_SOURCE_CHECK channel=${channel.id} result=$result")
        }
    }

    private suspend fun probeHls(request: Request): ProbeResult = suspendCancellableCoroutine { continuation ->
        val call = idleProbeClient.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = continuation.resume(ProbeResult.UNKNOWN)
            override fun onResponse(call: Call, response: Response) {
                val result = response.use {
                    when {
                        it.code == 404 || it.code == 410 -> ProbeResult.MISSING
                        !it.isSuccessful -> ProbeResult.UNKNOWN
                        else -> try {
                            val source = it.body?.source()
                            if (source != null && source.request(7) && source.readUtf8(7) == "#EXTM3U")
                                ProbeResult.REACHABLE else ProbeResult.UNKNOWN
                        } catch (_: IOException) { ProbeResult.UNKNOWN }
                    }
                }
                continuation.resume(result)
            }
        })
    }

    private fun isExternalGuideMatchChannel(channel:JaLiveChannel):Boolean =
        ("source-ntv" in channel.categories && channel.id.startsWith("ntv:")) ||
            ("source-daddylive" in channel.categories && channel.id.startsWith("daddylive:"))

    private fun signature(channels:List<JaLiveChannel>,guideSources:Map<String,String> = emptyMap()):String = java.security.MessageDigest.getInstance("SHA-256")
        .digest((channels.mapNotNull { channel ->
            when {
                channel.embeddedPlayerUrl == null -> channel.id
                isExternalGuideMatchChannel(channel) -> "${channel.id}:${channel.xmlTvGuideId.orEmpty()}"
                else -> channel.xmlTvGuideId?.let { "${channel.id}:$it" }
            }
        }.sorted().joinToString("\n")+"\npluto-v1"+(if(guideSources.isEmpty())"" else "\n"+guideSources.toSortedMap().entries.joinToString("\n"){ "${it.key}=${it.value}" })).toByteArray()).joinToString(""){"%02x".format(it)}

    suspend fun cachedGuideForDisplay(channels: List<JaLiveChannel>,guideSources:Map<String,String> = emptyMap()): JaLiveGuide? =
        cachedGuide(channels,guideSources) ?: if (guideSources.isEmpty() && channels.any { it.xmlTvGuideId != null }) {
            cachedGuide(channels.filter { it.embeddedPlayerUrl == null })
        } else null
    suspend fun cachedGuide(channels:List<JaLiveChannel>,guideSources:Map<String,String> = emptyMap()):JaLiveGuide? = withContext(Dispatchers.IO){
        val key=signature(channels,guideSources)
        memoryGuide?.takeIf{it.first==key}?.let{return@withContext it.second}
        val loaded=runCatching {
            val obj=JSONObject(File(root,"guide-$key.json").readText())
            require(obj.getString("signature")==key)
            val now=System.currentTimeMillis();val a=obj.getJSONArray("programs")
            val entries=(0 until a.length()).mapNotNull{index->val item=a.getJSONArray(index)
                if(item.getLong(2)<=now)null else JaLiveProgram(item.getString(0),item.getLong(1),item.getLong(2),item.getString(3))}
            JaLiveGuide(entries,obj.getLong("fetched"),obj.optBoolean("saved",false))
        }.getOrNull()
        loaded?.also{memoryGuide=key to it}
    }
    private data class Feed(val programs:List<JaLiveProgram>,val fetched:Long,val stale:Boolean)
    // StreamingApp retains this work across channel playback. Concurrent providers publish useful partial schedules.
    suspend fun guide(channels:List<JaLiveChannel>,force:Boolean=false,guideSources:Map<String,String> = emptyMap(),onPartial:suspend(JaLiveGuide)->Unit={}):JaLiveGuide = withContext(Dispatchers.IO){guideLock.withLock{
        val began=android.os.SystemClock.elapsedRealtime()
        val now=System.currentTimeMillis();val key=signature(channels,guideSources)
        val exactCache=cachedGuide(channels,guideSources)
        if(!force&&exactCache!=null){
            val rebuiltAt=File(root,"guide-$key.json").lastModified()
            if(!refreshDueAfterSix(rebuiltAt,now))return@withContext exactCache
        }
        val cached=exactCache ?: if (guideSources.isEmpty() && channels.any { it.xmlTvGuideId != null }) {
            cachedGuide(channels.filter { it.embeddedPlayerUrl == null })
        } else null
        val cancellation=currentCoroutineContext()
        suspend fun loadFeed(url:String,name:String,limit:Long,feedChannels:List<JaLiveChannel>,aliases:Map<String,String>):Feed? {
            val file=File(root,name);val etagFile=File(root,"$name.etag");var stale=false
            if(force||refreshDueAfterSix(file.lastModified(),now)) {
                try {
                    val builder=request(url).newBuilder()
                    val previousEtag=etagFile.takeIf{JaEpgRelayStore.isAllowedUrl(url)&&it.isFile}?.readText()?.takeIf{it.isNotBlank()}
                    if(previousEtag!=null)builder.header("If-None-Match",previousEtag)
                    client.newCall(builder.build()).execute().use{response->
                        if(response.code==304){
                            if(!file.isFile)throw IOException("Guide returned not-modified without a cached copy")
                            file.setLastModified(now)
                            return@use
                        }
                        if(!response.isSuccessful)throw IOException("Guide HTTP ${response.code}")
                        val body=response.body?:throw IOException("Empty guide")
                        val temp=File(root,"$name.download")
                        try{
                            LimitedInput(body.byteStream(),limit){cancellation.ensureActive()}.use{input->temp.outputStream().use{input.copyTo(it)}}
                            openGuide(temp).use{it.read()}
                            if(!temp.renameTo(file))throw IOException("Guide cache write failed")
                            if(JaEpgRelayStore.isAllowedUrl(url)){
                                val nextEtag=response.header("ETag")
                                if(nextEtag.isNullOrBlank())etagFile.delete()
                                else write(etagFile,nextEtag)
                            }
                        }finally{temp.delete()}
                    }
                }catch(e:CancellationException){throw e}catch(_:Exception){stale=true;if(!file.exists())return null}
            }
            return try{Feed(parseGuide(file,feedChannels,now,aliases){cancellation.ensureActive()},file.lastModified(),stale)}
            catch(e:CancellationException){throw e}catch(_:Exception){null}
        }
        val channelSources=guideSources.filter{(id,url)->channels.any{it.id==id}&&validGuideUrl(url)}
        val defaultChannels=channels.filter{it.id !in channelSources}
        val exact=defaultChannels.flatMap{channel->channel.urls.map{JaLiveTvRules.plutoId(it)}.filter{it.isNotBlank()}.distinct().map{it to channel.id}}
            .groupBy({it.first},{it.second}).mapNotNull{(id,targets)->targets.distinct().singleOrNull()?.let{id to it}}.toMap()
        val parts=mutableMapOf<String,Feed>();val partialLock=Mutex()
        suspend fun publish(provider:String,feed:Feed?) {
            if(feed==null)return
            partialLock.withLock {
                parts[provider]=feed
                val pluto=parts["pluto"]?.programs.orEmpty();val plutoIds=pluto.map{it.channel}.toSet()
                val primary=parts["primary"]?.programs.orEmpty().filterNot{it.channel in plutoIds}
                val alt=parts.filterKeys{it.startsWith("alt:")}.values.flatMap{it.programs}
                val altIds=alt.map{it.channel}.toSet()
                val updated=primary.filterNot{it.channel in altIds}+pluto.filterNot{it.channel in altIds}+alt;val updatedIds=updated.map{it.channel}.toSet()
                val partial=JaLiveGuide(updated+cached?.programs.orEmpty().filterNot{it.channel in updatedIds},now,true)
                withContext(Dispatchers.Main){onPartial(partial)}
            }
        }
        coroutineScope {
            val jobs=mutableListOf<kotlinx.coroutines.Deferred<Unit>>()
            if(defaultChannels.isNotEmpty()){
                jobs+=async { loadFeed("https://epg.pw/xmltv/epg_US.xml.gz","us-epg.xml.gz",48_000_000,defaultChannels,emptyMap()).also{publish("primary",it)};Unit }
                jobs+=async { if(exact.isEmpty())null else loadFeed("https://i.mjh.nz/PlutoTV/us.xml.gz","pluto-us.xml.gz",12_000_000,defaultChannels,exact).also{publish("pluto",it)};Unit }
            }
            channelSources.entries.groupBy({it.value},{it.key}).forEach{(url,ids)->
                val targets=channels.filter{it.id in ids}
                val fileName="country-${java.security.MessageDigest.getInstance("SHA-256").digest(url.toByteArray()).joinToString(""){"%02x".format(it)}}${if(url.lowercase(Locale.ROOT).endsWith(".gz"))".xml.gz" else ".xml"}"
                jobs+=async { loadFeed(url,fileName,96_000_000,targets,emptyMap()).also{publish("alt:$fileName",it)};Unit }
            }
            jobs.awaitAll()
        }
        if(parts.isEmpty())return@withContext cached?.copy(saved=true)?:throw IOException("Guide unavailable")
        val pluto=parts["pluto"]?.programs.orEmpty();val providerChannels=pluto.map{it.channel}.toSet()
        val alternate=parts.filterKeys{it.startsWith("alt:")}.values.flatMap{it.programs}
        val alternateChannels=alternate.map{it.channel}.toSet()
        val programs=parts["primary"]?.programs.orEmpty().filterNot{it.channel in providerChannels||it.channel in alternateChannels}+
            pluto.filterNot{it.channel in alternateChannels}+alternate
        val degraded=(defaultChannels.isNotEmpty()&&parts["primary"]==null)||(exact.isNotEmpty()&&parts["pluto"]==null)||parts.values.any{it.stale}
        val fetched=parts.values.minOf{it.fetched}
        val result=JaLiveGuide(programs,fetched,degraded)
        val a=JSONArray();programs.forEach{a.put(JSONArray().put(it.channel).put(it.start).put(it.end).put(it.title))}
        write(File(root,"guide-$key.json"),JSONObject().put("signature",key).put("fetched",fetched).put("saved",degraded).put("programs",a).toString())
        memoryGuide=key to result
        android.util.Log.i("JA_LIVE_TV","GUIDE_READY programs=${programs.size} channels=${result.byChannel.size} saved=$degraded elapsedMs=${android.os.SystemClock.elapsedRealtime()-began}")
        result
    }}
    private fun parseGuide(file:File,channels:List<JaLiveChannel>,now:Long,providerAliases:Map<String,String>,checkActive:()->Unit):List<JaLiveProgram> {
        // NTV and DaddyLive TV entries load embedded player pages, but still need
        // XMLTV schedules. Match those regular TV channels by guide ID or
        // conservative normalized names; NTV event streams are excluded.
        val guideChannels=channels.filter { it.embeddedPlayerUrl == null || isExternalGuideMatchChannel(it) }
        val ids=guideChannels.associateBy{it.id}
        val bases=guideChannels.groupBy{JaLiveTvRules.baseId(it.id)}
        val names=if(providerAliases.isNotEmpty())emptyMap() else guideChannels.flatMap{channel -> JaLiveTvRules.guideKeys(channel.id,channel.name).map{it to channel}}.groupBy({it.first},{it.second})
        val extraIds=if(providerAliases.isNotEmpty())emptyMap() else guideChannels.mapNotNull { channel ->
            channel.xmlTvGuideId?.let { it to channel.id }
        }.groupBy({it.first},{it.second})
        val aliases=providerAliases.mapValues{setOf(it.value)}.toMutableMap();val guideNames=mutableMapOf<String,MutableSet<String>>()
        val candidates=mutableMapOf<String,MutableSet<String>>()
        val keysByGuide=mutableMapOf<String,MutableSet<String>>()
        val sourceGroupSuffixes=setOf("IPTV-org USA","IPTV-org UK","DaddyLive TV USA","DaddyLive TV UK","NTV USA","NTV UK")
        val programs=mutableListOf<JaLiveProgram>()
        openGuide(file).use{xml -> LimitedInput(xml,256_000_000).use{input ->
            val parser=Xml.newPullParser()
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES,false)
            parser.setInput(input,"UTF-8")
            var event=parser.eventType;var guideId="";var channelMode=false;var schedule=false
            var start=0L;var end=0L;var programIds=emptySet<String>();var extraProgramIds=emptyList<String>();var title=""
            while(event!=XmlPullParser.END_DOCUMENT) {
                checkActive()
                if(event==XmlPullParser.DOCDECL)throw IOException("Guide DTD unsupported")
                if(event==XmlPullParser.START_TAG)when(parser.name) {
                    "channel"->{guideId=parser.getAttributeValue(null,"id")?:"";channelMode=true
                        val exact=ids[guideId]?.let{setOf(it.id)}
                            ?:bases[JaLiveTvRules.baseId(guideId)]?.singleOrNull()?.let{setOf(it.id)}
                        if(exact!=null)aliases[guideId]=exact
                    }
                    "display-name"->if(channelMode){
                        val displayName=parser.nextText().let { value ->
                            val suffix=value.substringAfterLast(" — ","")
                            if(suffix in sourceGroupSuffixes)value.substringBeforeLast(" — ") else value
                        }
                        val key=JaLiveTvRules.guideName(displayName)
                        guideNames.getOrPut(key){mutableSetOf()}.add(guideId)
                        keysByGuide.getOrPut(guideId){mutableSetOf()}.add(key)
                        names[key].orEmpty().forEach{candidates.getOrPut(guideId){mutableSetOf()}.add(it.id)}
                    }
                    "programme"->{
                        if(!schedule){
                            candidates.forEach{(id,targets)->if(id !in aliases&&targets.isNotEmpty()){
                                val keys=keysByGuide[id].orEmpty()
                                if(keys.any{guideNames[it]?.size==1})aliases[id]=targets
                            }};schedule=true
                        }
                        val xmlChannel=parser.getAttributeValue(null,"channel")
                        programIds=aliases[xmlChannel].orEmpty()
                        extraProgramIds=extraIds[xmlChannel].orEmpty()
                        if(programIds.isNotEmpty()||extraProgramIds.isNotEmpty()){
                            start=JaLiveTvRules.xmlTime(parser.getAttributeValue(null,"start")?:"")
                            end=JaLiveTvRules.xmlTime(parser.getAttributeValue(null,"stop")?:"")
                        }
                        title=""
                    }
                    "title"->if((programIds.isNotEmpty()||extraProgramIds.isNotEmpty())&&title.isEmpty())title=parser.nextText().take(300)
                }
                if(event==XmlPullParser.END_TAG)when(parser.name){
                    "channel"->channelMode=false
                    "programme"->{
                        if(start>=0&&end>start&&end>now&&start<now+172_800_000&&title.isNotBlank()){
                            for(id in programIds+extraProgramIds){
                                if(programs.size>=100_000)break
                                programs.add(JaLiveProgram(id,start,end,title))
                            }
                        }
                        programIds=emptySet();extraProgramIds=emptyList()
                    }
                }
                event=parser.next()
            }
        }}
        return programs.distinct().sortedBy{it.start}
    }
    private fun write(file:File,text:String){val temp=File(file.path+".tmp");temp.writeText(text);if(!temp.renameTo(file))throw IOException("Cache write failed")}
    private fun openGuide(file:File):InputStream {
        val input=file.inputStream().buffered()
        input.mark(2);val first=input.read();val second=input.read();input.reset()
        return if(first==0x1f&&second==0x8b)GZIPInputStream(input) else input
    }
    private fun validGuideUrl(value:String)=runCatching{val uri=java.net.URI(value);val host=uri.host?.lowercase(Locale.ROOT).orEmpty();uri.scheme.equals("https",true)&&uri.userInfo==null&&uri.fragment==null&&((host=="iptv-epg.org"||host.endsWith(".iptv-epg.org"))||JaEpgRelayStore.isAllowedUrl(value))}.getOrDefault(false)
    private fun webUrl(value:String)=runCatching{val u=java.net.URI(value);u.scheme in setOf("http","https")&&!u.host.isNullOrBlank()&&u.userInfo==null}.getOrDefault(false)
    private class LimitedInput(input:InputStream,private val limit:Long,private val checkActive:()->Unit={}):FilterInputStream(input){
        private var count=0L
        private fun add(n:Int){checkActive();if(n>0){count+=n;if(count>limit)throw IOException("Response exceeds limit")}}
        override fun read():Int=super.read().also{if(it>=0)add(1)}
        override fun read(b:ByteArray,off:Int,len:Int):Int=`in`.read(b,off,len).also{add(it)}
    }
}
