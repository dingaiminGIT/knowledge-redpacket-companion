package com.dingaimin.dedaocompanion

import android.content.Context
import android.content.SharedPreferences
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.LinkedHashMap
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

/**
 * One-shot authenticated-session broker.
 *
 * The server is deliberately reachable only over Android's loopback interface. 得到 loads the tiny
 * page, its native bridge makes the signed request using its own session, and the page posts only
 * allow-listed playback metadata back here. Credentials and response bodies never leave 得到.
 */
class DedaoBridgeServer private constructor(private val context: Context) {
    private val prefs = context.getSharedPreferences("page_probe", Context.MODE_PRIVATE)
    private val attempt = prefs.getString("scan_attempt_id", null)
    private fun current() = !closed && prefs.getBoolean("scan_requested", false) &&
        prefs.getString("scan_attempt_id", null) == attempt
    private val nonce: String
    private var serverSocket: ServerSocket? = null
    @Volatile private var closed: Boolean = false

    init {
        val random: ByteArray = ByteArray(24)
        SecureRandom().nextBytes(random)
        val value: StringBuilder = StringBuilder(random.size * 2)
        for (item: Byte in random) value.append(
            String.format(Locale.US, "%02x", item.toInt() and 0xff)
        )
        nonce = value.toString()
    }

    @Throws(IOException::class)
    private fun open() {
        serverSocket = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        serverSocket!!.setSoTimeout(TIMEOUT_MS)
        DiagnosticReport.mark(context, "server_listening", "port=" + serverSocket!!.getLocalPort())
        val worker: Thread = Thread(Runnable({ this.serve() }), "dedao-session-bridge")
        worker.setDaemon(true)
        worker.start()
    }

    private fun bridgeUrl(): String {
        return "http://127.0.0.1:" + serverSocket!!.getLocalPort() + "/bridge/" + nonce
    }

    private fun serve() {
        var completed: Boolean = false
        try {
            while (!closed && !completed) {
                serverSocket!!
                    .accept()
                    .use({ socket ->
                        socket.setSoTimeout(5000)
                        completed = handle(socket)
                    })
            }
        } catch (error: Exception) {
            if (!closed) {
                DiagnosticReport.mark(context, "server_timeout", error.javaClass.getSimpleName())
                finishFailure("登录态确认超时，可重试；仍失败再使用兼容模式")
            }
        } finally {
            close()
            synchronized(LOCK) { if (active == this) active = null }
        }
    }

    @Throws(IOException::class)
    private fun handle(socket: Socket): Boolean {
        val input: BufferedInputStream = BufferedInputStream(socket.getInputStream())
        val requestLine: String? = readLine(input)
        if (requestLine == null || requestLine!!.isBlank()) return false
        val parts: Array<String> =
            requestLine!!.split((" ").toRegex()).dropLastWhile({ it.isEmpty() }).toTypedArray()
        if (parts.size < 2) {
            respond(socket, 400, "text/plain; charset=utf-8", "bad request")
            return false
        }
        val headers: MutableMap<String, String> = LinkedHashMap<String, String>()
        while (true) {
            val line = readLine(input) ?: break
            if (line.isEmpty()) break
            val split: Int = line!!.indexOf(':')
            if (split > 0)
                headers.put(
                    line!!.substring(0, split).trim({ it <= ' ' }).lowercase(Locale.US),
                    line!!.substring(split + 1).trim({ it <= ' ' }),
                )
        }
        val method: String = parts[0]
        val path: String = parts[1]
        if ("GET" == method && path == "/bridge/" + nonce) {
            DiagnosticReport.mark(context, "page_loaded", "得到已读取本机确认页")
            respond(socket, 200, "text/html; charset=utf-8", page())
            return false
        }
        val eventPrefix: String = "/event/" + nonce + "?stage="
        if ("GET" == method && path.startsWith(eventPrefix)) {
            val stage: String =
                path.substring(eventPrefix.length).replace(("[^a-zA-Z0-9_-]").toRegex(), "")
            DiagnosticReport.mark(context, if (stage.isEmpty()) "page_event" else stage, "来自得到确认页")
            respond(socket, 200, "application/json", "{\"ok\":true}")
            return false
        }
        if ("POST" != method || path != "/result/" + nonce) {
            respond(socket, 404, "text/plain; charset=utf-8", "not found")
            return false
        }
        val length: Int = headers["content-length"]?.toIntOrNull() ?: -1

        if (length < 0 || length > MAX_BODY_BYTES) {
            respond(socket, 413, "application/json", "{\"ok\":false}")
            return false
        }
        val body: ByteArray = ByteArray(length)
        var offset: Int = 0
        while (offset < length) {
            val read: Int = input.read(body, offset, length - offset)
            if (read < 0) break
            offset += read
        }
        if (offset != length) {
            respond(socket, 400, "application/json", "{\"ok\":false}")
            return false
        }
        DiagnosticReport.mark(context, "result_received", "bytes=" + length)
        if (!current()) {
            respond(socket, 409, "application/json", "{}")
            return true
        }
        val saved: Int = storeSanitized(String(body, StandardCharsets.UTF_8))
        if (saved < 0) {
            finishFailure("同步失败，请重试")
            respond(socket, 422, "application/json", "{\"ok\":false}")
        } else {
            respond(socket, 200, "application/json", "{\"ok\":true}")
            val pages = prefs.getInt("scan_pages", 0)
            val cached = prefs.getInt("scan_expiry_cached", 0)
            DiagnosticReport.mark(context, "result_saved", "count=$saved pages=$pages cached=$cached")
            returnToCompanion(true)
        }
        return true
    }

    private fun storeSanitized(body: String): Int {
        try {
            val root: JSONObject = JSONObject(body)
            val submitted: JSONArray? = root.optJSONArray("items")
            if (submitted == null) return -1
            val stored: JSONArray = JSONArray()
            val seen: LinkedHashMap<String, Boolean> = LinkedHashMap<String, Boolean>()
            var i: Int = 0
            while (i < submitted!!.length() && stored.length() < 200) {
                val raw: JSONObject? = submitted!!.optJSONObject(i)
                if (raw == null || !raw!!.optBoolean("hasRights", false)) {
                    i++
                    continue
                }
                val id: String = clean(raw!!.optString("id"), 160)
                val title: String = clean(raw!!.optString("title"), 300)
                val audioId: String = clean(raw!!.optString("audioId"), 300)
                if (id.isEmpty() || title.isEmpty() || audioId.isEmpty()) {
                    i++
                    continue
                }
                val key: String = "${raw!!.optInt("type")}:$id"
                if (seen.put(key, java.lang.Boolean.TRUE) != null) {
                    i++
                    continue
                }
                val item: RedPacketItem =
                    RedPacketItem(
                        id,
                        raw!!.optInt("type"),
                        clean(raw!!.optString("course"), 300),
                        title,
                        clean(raw!!.optString("deepLink"), 1000),
                        audioId,
                        Math.max(0L, raw!!.optLong("claimedAt")),
                        raw!!.optBoolean("completed", false),
                        clean(raw!!.optString("expiresOn"), 40),
                    )
                stored.put(item.toJson())
                i++
            }
            val incoming = QueueStore.decode(stored.toString())
            val prevStamp = prefs.getLong("scan_success_at", 0L)
            val prevDate = if (prevStamp > 0L) Instant.ofEpochMilli(prevStamp).atZone(ZoneId.systemDefault()).toLocalDate() else null
            val listCapped = root.optBoolean("listCapped")
            val result = SyncPolicy.merge(
                QueueStore.readScannedItems(prefs.getString("scan_items", "[]").orEmpty()),
                incoming,
                root.optString("status"),
                root.optBoolean("listComplete"),
                submitted.length(),
                listCapped,
                prevDate,
                LocalDate.now(),
            )
            if (result.outcome == SyncPolicy.Outcome.FAILED) return -1
            val status = when (result.outcome) {
                SyncPolicy.Outcome.EMPTY -> "已确认暂无有效红包"
                SyncPolicy.Outcome.PARTIAL -> "部分结果待确认"
                else -> "已由得到确认 ${result.items.size} 条有效红包"
            }
            val now = System.currentTimeMillis()
            val encodedItems = JSONArray(result.items.map { it.toJson() }).toString()
            val edit = prefs.edit()
                .putString("scan_items", encodedItems)
                .putStringSet("scan_stale_dates", result.stale)
                .putInt("scan_count", result.items.size)
                .putInt("scan_pages", root.optInt("pages", 0).coerceAtLeast(0))
                .putInt("scan_expiry_cached", root.optInt("expiryCached", 0).coerceAtLeast(0))
                .putInt("scan_expired_skipped", (root.optInt("examined") - incoming.size).coerceAtLeast(0))
                .putBoolean("scan_requested", false).remove("scan_return_to_app")
                .putString("scan_source", result.outcome.source).putString("scan_status", status)
                .putLong("scan_finished_at", now)
            if (result.confirmed) edit.putLong("scan_success_at", now)
            if (result.confirmed || (root.optBoolean("listComplete") || listCapped) && submitted.length() == incoming.size)
                edit.putBoolean("rights_verified", true)
            synchronized(LOCK) {
                if (!current() || !edit.commit()) return -1
            }
            QueueStore.seedScannedItems(encodedItems, result.items)
            return result.items.size
        } catch (error: Exception) {
            DiagnosticReport.mark(context, "result_parse_failed", error.javaClass.getSimpleName())
            return -1
        }
    }

    private fun clean(value: String?, maxLength: Int): String {
        if (value == null) return ""
        val result: String = value!!.replace('\u0000', ' ').trim({ it <= ' ' })
        return if (result.length <= maxLength) result else result.substring(0, maxLength)
    }

    private fun finishFailure(status: String) {
        if (!current()) return
        val preferences: SharedPreferences =
            context.getSharedPreferences("page_probe", Context.MODE_PRIVATE)
        preferences
            .edit()
            .putBoolean("scan_requested", false)
            .remove("scan_return_to_app")
            .putString("scan_source", "bridge_failed")
            .putLong("scan_finished_at", System.currentTimeMillis())
            .putString("scan_status", status)
            .apply()
        DiagnosticReport.mark(context, "bridge_failed", status)
        returnToCompanion(false)
    }

    private fun returnToCompanion(success: Boolean) {
        if (!closed && prefs.getString("scan_attempt_id", null) == attempt) BridgeReturn.request(context, success)
    }

    @Throws(IOException::class)
    private fun respond(socket: Socket, status: Int, type: String, content: String) {
        val body: ByteArray = content.toByteArray(StandardCharsets.UTF_8)
        val reason: String = if (status == 200) "OK" else "Error"
        val header: String =
            ("HTTP/1.1 " +
                status +
                " " +
                reason +
                "\r\n" +
                "Content-Type: " +
                type +
                "\r\n" +
                "Content-Length: " +
                body.size +
                "\r\n" +
                "Cache-Control: no-store\r\n" +
                "Content-Security-Policy: default-src 'none'; script-src 'unsafe-inline'; " +
                "connect-src 'self'; style-src 'unsafe-inline'\r\n" +
                "Connection: close\r\n\r\n")
        val output: BufferedOutputStream = BufferedOutputStream(socket.getOutputStream())
        output.write(header.toByteArray(StandardCharsets.US_ASCII))
        output.write(body)
        output.flush()
    }

    @Throws(IOException::class)
    private fun readLine(input: BufferedInputStream): String? {
        val output: ByteArrayOutputStream = ByteArrayOutputStream()
        var previous: Int = -1
        while (output.size() < 8192) {
            val current = input.read()
            if (current < 0) break
            if (previous == '\r'.toInt() && current == '\n'.toInt()) {
                val bytes: ByteArray = output.toByteArray()
                return String(bytes, 0, Math.max(0, bytes.size - 1), StandardCharsets.US_ASCII)
            }
            output.write(current)
            previous = current
        }
        return if (output.size() == 0) null
        else String(output.toByteArray(), StandardCharsets.US_ASCII)
    }

    private fun knownExpiryJson(): String {
        val stamp = prefs.getLong("scan_success_at", 0L)
        if (stamp <= 0L) return "{}"
        val confirmedDate = Instant.ofEpochMilli(stamp).atZone(ZoneId.systemDefault()).toLocalDate()
        val staleKeys = prefs.getStringSet("scan_stale_dates", emptySet()).orEmpty()
        val cachedItems = QueueStore.readScannedItems(prefs.getString("scan_items", "[]").orEmpty())
        val map = SyncPolicy.buildKnownExpiryMap(cachedItems, confirmedDate, LocalDate.now(), staleKeys)
        if (map.isEmpty()) return "{}"
        val obj = JSONObject()
        for ((audioId, info) in map) {
            val entry = JSONObject()
            entry.put("expiresOn", info.expiresOn)
            if (info.claimedAtSeconds > 0L) entry.put("claimedAt", info.claimedAtSeconds)
            obj.put(audioId, entry)
        }
        return obj.toString().replace("</", "<\\/")
    }

    private fun page(): String {
        return """
                <!doctype html><html><head><meta name="viewport" content="width=device-width,initial-scale=1">
                <title>正在确认知识红包</title><style>
                body{font-family:sans-serif;background:#fafafa;color:#1d1f24;display:flex;min-height:90vh;align-items:center;justify-content:center;margin:0}
                main{text-align:center;padding:28px}.dot{color:#ff6a2a;font-size:34px}p{color:#70747e;font-size:14px}a{display:none;margin:28px auto 0;padding:14px 26px;border-radius:10px;background:#ff6a2a;color:white;text-decoration:none;font-weight:700}
                </style></head><body><main><div class="dot">●</div><h3>正在确认有效红包</h3><p id="s">正在连接得到…</p><a id="r" href="dedaocompanion://bridge/complete">返回知识红包伴侣</a></main><script>
                (()=>{const out={items:[],examined:0,pages:0,expiryCached:0,status:'failed',listComplete:false,listCapped:false},deadline=Date.now()+40000,seen=new Set(),knownExpiryMap=window.__KNOWN_EXPIRY__||/*KNOWN_EXPIRY_MAP*/{};let nativeBridge=null;
                const event=stage=>fetch('/event/%NONCE%?stage='+stage,{cache:'no-store'}).catch(()=>{});
                const parse=v=>{if(typeof v==='string'){try{return JSON.parse(v)}catch(e){return v}}return v};
                const walk=(v,fn,depth=0)=>{v=parse(v);if(!v||depth>12)return;if(Array.isArray(v)){v.forEach(x=>walk(x,fn,depth+1));return}if(typeof v==='object'){fn(v);Object.keys(v).forEach(k=>walk(v[k],fn,depth+1))}};
                const expiry=response=>{let value='';walk(response,o=>{if(!value&&typeof o.red_packet_expire_day==='string')value=o.red_packet_expire_day.trim()});return value};
                const cachedExpiry=item=>{const entry=knownExpiryMap[item.audioId]||knownExpiryMap[item.id];if(!entry)return '';if(typeof entry==='string')return entry.trim();if(typeof entry==='object'&&typeof entry.expiresOn==='string'){if(entry.claimedAt>0&&item.claimedAt>0&&entry.claimedAt!==item.claimedAt)return '';return entry.expiresOn.trim()}return ''};
                const collect=response=>{let added=0,expired=0;walk(response,o=>{if(!o.authority_intro||typeof o.authority_intro.red_packet_rights!=='boolean')return;out.examined++;
                  if(o.authority_intro.red_packet_rights!==true){expired++;return;}const a=o.is_article_collection&&o.article_item?o.article_item:o;
                  const resource=a.resource||{},audio=String(resource.audio_id||'').trim(),id=String(a.id||a.product_id||'').trim(),title=String(a.product_title||a.title||'').trim();
                  if(!audio||!id||!title){out.incomplete=true;return;}const key=String(a.product_type||o.product_type||0)+':'+id;if(seen.has(key))return;seen.add(key);
                  const progress=(a.progress_intro||o.progress_intro||{}).progress;
                  const directExp=typeof o.red_packet_expire_day==='string'?o.red_packet_expire_day.trim():(typeof a.red_packet_expire_day==='string'?a.red_packet_expire_day.trim():'');
                  out.items.push({hasRights:true,id,type:Number(a.product_type||o.product_type||0),course:String(o.product_title||o.title||''),title,
                    deepLink:String(a.dd_url||a.ddurl||o.dd_url||o.ddurl||''),audioId:audio,claimedAt:Number(o.collection_timestamp||0),
                    completed:a.is_finished===1||o.is_finished===1||Number(progress)>=100,
                    parentId:Number(o.product_id||o.id||0),parentType:Number(o.product_type||0),expiresOn:directExp});added++;});return {added,expired};};
                const more=response=>{let yes=false;walk(response,o=>{if(o.is_more===true||o.is_more===1)yes=true});return yes};
                const cursor=response=>{let value=0;walk(response,o=>{const n=Number(o.collection_timestamp||0);if(n>0&&(value===0||n<value))value=n});return value};
                const bridge=()=>new Promise((resolve,reject)=>{let tries=0;const ready=()=>{if(window.WebViewJavascriptBridge)return resolve(window.WebViewJavascriptBridge);if(++tries>80)return reject(Error('bridge unavailable'));setTimeout(ready,100)};ready()});
                const load=(b,params,path='/mustard-view/v1/red_packet/category/list')=>new Promise((resolve,reject)=>{let done=false;const timer=setTimeout(()=>{if(!done)reject(Error('request timeout'))},Math.max(1,Math.min(10000,deadline-Date.now())));
                  const message={sdkType:'network.load',seqid:'redpacket_'+Date.now()+'_'+Math.random(),data:{url:'${'$'}_ENTREE_DOMAIN_$'+path,method:'POST',proxyType:'gateway/entree',contentType:'application/json',params}};
                  try{b.send(message,r=>{done=true;clearTimeout(timer);resolve(parse(r))})}catch(e){clearTimeout(timer);reject(e)}});
                const query=async(b,params,path)=>{
                  for(let attempt=0;attempt<2;attempt++){
                    if(Date.now()>=deadline)throw Error('budget');
                    try{
                      const r=await load(b,params,path);
                      if(!r||typeof r!=='object'||r.error||r.success===false||
                         (r.code!=null&&![0,200].includes(Number(r.code))))throw Error('bad response');
                      return r;
                    }catch(e){if(attempt)throw e}
                  }
                };
                const listPage=response=>{
                  let array=null,hasMarker=false;
                  const containers=[response,parse(response.data),parse(response.c),parse(response.result)];
                  for(const o of containers){
                    if(!o||typeof o!=='object')continue;
                    if(o.error||o.success===false)throw Error('failed page');
                    if('is_more' in o){
                      if(![0,1,true,false].includes(o.is_more))throw Error('invalid cursor flag');
                      hasMarker=true;
                    }
                    for(const k of ['items','list','red_packet_list','category_list']){
                      if(Array.isArray(o[k])&&array===null)array=o[k];
                    }
                  }
                  const count=out.examined;
                  const stats=collect(response);
                  if(!array&&out.examined===count)throw Error('unrecognized page');
                  if(array&&array.length&&out.examined===count)throw Error('invalid rows');
                  if(array&&array.length>out.examined-count)out.incomplete=true;
                  if(!hasMarker&&out.examined-count>=20)out.incomplete=true;
                  return stats;
                };
                const enrich=async b=>{let next=0;const worker=async()=>{while(next<out.items.length){const item=out.items[next++];try{if(!item.expiresOn){const hit=cachedExpiry(item);if(hit){item.expiresOn=hit;out.expiryCached++}else if(item.parentId>0&&item.parentType>0){const response=await query(b,{article_id:Number(item.id),pid:item.parentId,ptype:item.parentType},'/bauhinia/v1/class/player/info');item.expiresOn=expiry(response)}}}catch(e){}delete item.parentId;delete item.parentType}};
                  const workers=[];for(let i=0;i<Math.min(6,out.items.length);i++)workers.push(worker());await Promise.all(workers)};
                const showReturn=success=>{const href='dedaocompanion://bridge/'+(success?'complete':'failed'),a=document.getElementById('r');a.href=href;a.style.display='block';
                  const navigate=()=>{try{if(nativeBridge){nativeBridge.send({sdkType:'jump.universal',seqid:'redpacket_return_'+Date.now(),data:{type:'scheme',route:href}},()=>{});return}}catch(e){}try{location.href=href}catch(e){}};
                  a.onclick=e=>{e.preventDefault();navigate()};setTimeout(navigate,250)};
                const run=async()=>{
                  const keepalive=setInterval(()=>event('query_active'),8000);
                  let cleanComplete=false;
                  try{
                    await event('page_script_started');
                    const b=await bridge();nativeBridge=b;
                    await event('js_bridge_ready');
                    document.getElementById('s').textContent='正在读取红包列表…';
                    let max=0,listFailed=false,pages=0,consecutiveExpiredPages=0,earlyStopped=false;
                    for(let page=0;page<10;page++){
                      const params={count:20,type:0};
                      if(max>0)params.max_timestamp=max;
                      try {
                        const response=await query(b,params);
                        const stats=listPage(response);
                        pages++;
                        if(pages===1)event('list_fetching');
                        if(!more(response)){out.listComplete=!out.incomplete;break}
                        if(stats.added===0&&stats.expired>0)consecutiveExpiredPages++;
                        else consecutiveExpiredPages=0;
                        if(!out.incomplete&&((out.items.length>0&&consecutiveExpiredPages>=1)||consecutiveExpiredPages>=2)){earlyStopped=true;break}
                        const next=cursor(response);
                        if(!next||(max&&next>=max)){listFailed=true;break}
                        max=next;
                      }catch(e){listFailed=true;break}
                    }
                    out.pages=pages;
                    if(!listFailed&&!out.listComplete&&!out.incomplete&&(pages===10||earlyStopped))out.listCapped=true;
                    document.getElementById('s').textContent='正在读取红包有效期…';
                    await enrich(b);
                    cleanComplete=!listFailed&&!out.incomplete&&(out.listComplete||out.listCapped)&&out.items.every(x=>x.expiresOn);
                    out.status=out.items.length
                      ? (out.listComplete&&out.items.every(x=>x.expiresOn)?'complete':'partial')
                      : ((out.listComplete||out.listCapped)?'empty':'failed');
                    await event('api_query_complete');
                  }catch(e){out.status='failed'}
                  finally{clearInterval(keepalive)}
                  let ok=false;
                  try{
                    const result=await fetch('/result/%NONCE%',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(out)});
                    ok=result.ok&&out.status!=='failed';
                  }catch(e){}
                  document.getElementById('s').textContent=ok
                    ? (cleanComplete
                        ? (out.items.length?'已确认 '+out.items.length+' 条有效红包，正在返回伴侣。':'已确认暂无有效红包，正在返回伴侣。')
                        : '部分信息待确认，正在返回伴侣。')
                    : '确认失败，请返回伴侣应用重试';
                  showReturn(ok);
                };run();})();
                </script></body></html>
                """
            .replace("/*KNOWN_EXPIRY_MAP*/{}", knownExpiryJson())
            .replace("%NONCE%", nonce)
    }

    private fun close() {
        closed = true
        synchronized(LOCK) { if (active == this) BridgeKeepAliveService.stop(context) }
        if (serverSocket != null) {
            try {
                serverSocket!!.close()
            } catch (ignored: IOException) {}
        }
    }

    companion object {
        private val MAX_BODY_BYTES: Int = 512 * 1024
        private val TIMEOUT_MS: Int = 50_000
        private val LOCK: Any = Any()
        private var active: DedaoBridgeServer? = null

        @Throws(IOException::class)
        fun start(context: Context): String {
            synchronized(LOCK) {
                if (active != null) active!!.close()
                val server: DedaoBridgeServer = DedaoBridgeServer(context.getApplicationContext())
                BridgeKeepAliveService.start(context)
                try {
                    server.open()
                } catch (error: IOException) {
                    BridgeKeepAliveService.stop(context)
                    DiagnosticReport.mark(
                        context,
                        "server_start_failed",
                        error.javaClass.getSimpleName(),
                    )
                    throw error
                }

                active = server
                return server.bridgeUrl()
            }
        }
    }
}
