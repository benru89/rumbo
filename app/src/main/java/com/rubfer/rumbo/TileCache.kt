package com.rubfer.rumbo

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.ConnectivityManager
import android.util.Log
import android.util.LruCache
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * Slippy-map tile fetcher for OpenStreetMap, with memory + disk caching.
 *
 * The OSM tile policy requires an identifying User-Agent and forbids bulk downloading, so:
 * tiles are cached to disk forever (map data barely changes at this scale), only tiles that
 * are actually on screen are requested, and at most two fetches run at once.
 */
object TileCache {

    const val TILE_SIZE = 256
    private const val TAG = "GNSS"
    private const val UA = "Rumbo/1.1 (personal Wear OS run tracker)"

    // 256*256*4B = 256 KB per tile; 16 tiles ≈ 4 MB, safe on a 1 GB watch.
    private val mem = object : LruCache<String, Bitmap>(16) {
        override fun sizeOf(key: String, value: Bitmap) = 1
    }
    private val pool = Executors.newFixedThreadPool(2)
    private val inFlight = HashSet<String>()
    private val failed = HashSet<String>()

    fun key(z: Int, x: Int, y: Int) = "$z/$x/$y"

    /**
     * Returns the tile if it's already in memory. Otherwise kicks off a load (disk, then
     * network) and calls [onReady] when it lands, so the view can just invalidate.
     */
    fun get(ctx: Context, z: Int, x: Int, y: Int, onReady: () -> Unit): Bitmap? {
        val k = key(z, x, y)
        mem.get(k)?.let { return it }

        synchronized(inFlight) {
            if (k in inFlight || k in failed) return null
            inFlight.add(k)
        }

        val appCtx = ctx.applicationContext
        pool.execute {
            val bmp = loadFromDisk(appCtx, z, x, y) ?: downloadTile(appCtx, z, x, y)
            synchronized(inFlight) { inFlight.remove(k) }
            if (bmp != null) {
                mem.put(k, bmp)
                onReady()
            } else {
                // Don't hammer a tile that failed; a later session can retry from a clean state.
                synchronized(inFlight) { failed.add(k) }
            }
        }
        return null
    }

    private fun tileFile(ctx: Context, z: Int, x: Int, y: Int) =
        File(ctx.cacheDir, "tiles/$z/$x/$y.png")

    private fun loadFromDisk(ctx: Context, z: Int, x: Int, y: Int): Bitmap? {
        val f = tileFile(ctx, z, x, y)
        if (!f.exists() || f.length() == 0L) return null
        return runCatching { BitmapFactory.decodeFile(f.absolutePath) }.getOrNull()
    }

    private fun downloadTile(ctx: Context, z: Int, x: Int, y: Int): Bitmap? {
        if (!hasNetwork(ctx)) return null
        return try {
            val conn = (URL("https://tile.openstreetmap.org/$z/$x/$y.png")
                .openConnection() as HttpURLConnection).apply {
                setRequestProperty("User-Agent", UA)   // required by the OSM tile policy
                connectTimeout = 12_000
                readTimeout = 12_000
            }
            if (conn.responseCode !in 200..299) {
                Log.w(TAG, "tile $z/$x/$y HTTP ${conn.responseCode}")
                return null
            }
            val bytes = conn.inputStream.use { it.readBytes() }
            val f = tileFile(ctx, z, x, y)
            f.parentFile?.mkdirs()
            f.writeBytes(bytes)
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        } catch (e: Exception) {
            Log.w(TAG, "tile $z/$x/$y failed: ${e.javaClass.simpleName}")
            null
        }
    }

    fun hasNetwork(ctx: Context): Boolean = runCatching {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        @Suppress("DEPRECATION")
        cm.activeNetworkInfo?.isConnected == true
    }.getOrDefault(false)
}
