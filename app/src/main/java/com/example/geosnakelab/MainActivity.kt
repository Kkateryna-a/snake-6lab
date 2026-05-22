package com.example.geosnakelab

import android.content.Intent
import android.graphics.Color
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Bundle
import android.preference.PreferenceManager
import android.util.Log
import android.view.MotionEvent
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.osmdroid.config.Configuration
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Marker
import org.osmdroid.views.overlay.Polyline
import kotlin.math.abs
import kotlin.math.sqrt

class GraphNode(val id: Long, val point: GeoPoint) {
    val neighbors = mutableListOf<GraphNode>()
}

class MainActivity : AppCompatActivity() {

    private lateinit var map: MapView
    private lateinit var playerMarker: Marker

    private val allNodes = mutableMapOf<Long, GraphNode>()
    private val client = OkHttpClient()
    private val toneGen = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 100)

    private var currentNode: GraphNode? = null
    private var targetNode: GraphNode? = null
    private var appleNode: GraphNode? = null
    private var appleMarker: Marker? = null
    private var isPlaying = false
    private var score = 0
    private val totalApples = 5

    private var isTouching = false
    private var touchX = 0f
    private var touchY = 0f
    private var currentMovementVector = Pair(1.0, 0.0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Configuration.getInstance().load(
            applicationContext,
            PreferenceManager.getDefaultSharedPreferences(applicationContext)
        )
        setContentView(R.layout.activity_main)

        map = findViewById(R.id.map)
        map.setTileSource(TileSourceFactory.MAPNIK)
        map.setMultiTouchControls(false)

        val centerPoint = GeoPoint(51.4925, 31.3023)
        map.controller.setZoom(18.5)
        map.controller.setCenter(centerPoint)

        Toast.makeText(this, "Генерація рівня...", Toast.LENGTH_SHORT).show()
        fetchRoadsFromOverpass(centerPoint.latitude, centerPoint.longitude, 350)
    }

    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean {
        ev?.let {
            when (it.action) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                    isTouching = true
                    touchX = it.x
                    touchY = it.y
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    isTouching = false
                }
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun removeAppleWithAnimation(marker: Marker) {
        map.overlays.remove(marker)
        map.invalidate()
    }

    private fun saveHighScore(newScore: Int) {
        val prefs = getSharedPreferences("SnakeGamePrefs", MODE_PRIVATE)
        val oldHighScore = prefs.getInt("high_score", 0)
        if (newScore > oldHighScore) {
            prefs.edit().putInt("high_score", newScore).apply()
            Toast.makeText(this, "НОВИЙ РЕКОРД: $newScore!", Toast.LENGTH_SHORT).show()
        }
    }

    private fun gameOver() {
        isPlaying = false
        saveHighScore(score)
        runOnUiThread {
            AlertDialog.Builder(this)
                .setTitle("ПЕРЕМОГА!")
                .setMessage("Твій рахунок: $score. Спробуєш ще?")
                .setPositiveButton("Грати знову") { _, _ ->
                    val intent = Intent(this, MainActivity::class.java)
                    finish()
                    startActivity(intent)
                }
                .setNegativeButton("Вихід") { _, _ -> finishAffinity() }
                .show()
        }
    }

    private fun updateScore(newScore: Int) {
        runOnUiThread {
            val tvScore = findViewById<TextView>(R.id.tvScore)
            tvScore.text = "Яблук: $newScore / $totalApples"
        }
    }

    private fun fetchRoadsFromOverpass(lat: Double, lon: Double, radius: Int) {
        lifecycleScope.launch(Dispatchers.IO) {
            val query = "[out:json];way[\"highway\"](around:$radius,$lat,$lon);(._;>;);out;"
            val encodedQuery = java.net.URLEncoder.encode(query, "UTF-8")
            val url = "https://overpass-api.de/api/interpreter?data=$encodedQuery"

            val request = Request.Builder()
                .url(url)
                .addHeader("User-Agent", "GeoSnakeLab_Chernihiv_Student_Project/1.0")
                .build()

            try {
                val response = client.newCall(request).execute()
                val responseData = response.body?.string()

                if (response.isSuccessful && responseData != null) {
                    parseOverpassJson(responseData)
                }
            } catch (e: Exception) {
                Log.e("GeoSnake", "Помилка мережі: ${e.message}")
            }
        }
    }

    private suspend fun parseOverpassJson(jsonString: String) {
        withContext(Dispatchers.Default) {
            val jsonObject = JSONObject(jsonString)
            val elements = jsonObject.getJSONArray("elements")

            for (i in 0 until elements.length()) {
                val el = elements.getJSONObject(i)
                if (el.getString("type") == "node") {
                    val id = el.getLong("id")
                    val lLat = el.getDouble("lat")
                    val lLon = el.getDouble("lon")
                    allNodes[id] = GraphNode(id, GeoPoint(lLat, lLon))
                }
            }

            val roadLines = mutableListOf<List<GeoPoint>>()
            for (i in 0 until elements.length()) {
                val el = elements.getJSONObject(i)
                if (el.getString("type") == "way") {
                    val nodesArray = el.getJSONArray("nodes")
                    val wayPoints = mutableListOf<GeoPoint>()

                    for (j in 0 until nodesArray.length()) {
                        val nodeId = nodesArray.getLong(j)
                        val node = allNodes[nodeId]

                        if (node != null) {
                            wayPoints.add(node.point)
                            if (j > 0) {
                                val prevNode = allNodes[nodesArray.getLong(j - 1)]
                                if (prevNode != null) {
                                    node.neighbors.add(prevNode)
                                    prevNode.neighbors.add(node)
                                }
                            }
                        }
                    }
                    roadLines.add(wayPoints)
                }
            }

            withContext(Dispatchers.Main) {
                drawRoadsAndStartGame(roadLines)
            }
        }
    }

    private fun drawRoadsAndStartGame(roadLines: List<List<GeoPoint>>) {
        for (points in roadLines) {
            val line = Polyline()
            line.setPoints(points)
            line.color = Color.argb(120, 41, 128, 185)
            line.width = 25f
            map.overlays.add(line)
        }

        currentNode = allNodes.values.firstOrNull { it.neighbors.size > 2 } ?: allNodes.values.firstOrNull { it.neighbors.isNotEmpty() }

        if (currentNode != null) {
            playerMarker = Marker(map)
            playerMarker.position = currentNode!!.point
            playerMarker.setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_CENTER)
            playerMarker.icon = resources.getDrawable(android.R.drawable.presence_online, null)
            map.overlays.add(playerMarker)

            map.controller.setCenter(currentNode!!.point)

            Toast.makeText(this, "Погнали! Тримай палець куди повзти!", Toast.LENGTH_LONG).show()
            startGameLoop()
            spawnApple()
        }
    }

    private fun spawnApple() {
        val availableNodes = allNodes.values.filter { it != currentNode }
        if (availableNodes.isEmpty()) return

        appleNode = availableNodes.random()

        runOnUiThread {
            appleMarker?.let { map.overlays.remove(it) }
            appleMarker = Marker(map).apply {
                position = appleNode!!.point
                icon = resources.getDrawable(android.R.drawable.presence_busy, null)
                title = "Яблуко"
            }
            map.overlays.add(appleMarker)
            map.invalidate()
        }
    }

    private fun startGameLoop() {
        isPlaying = true
        lifecycleScope.launch(Dispatchers.Default) {
            while (isPlaying) {
                val current = currentNode
                if (targetNode == null && current != null) {
                    var nextNode: GraphNode? = null

                    if (isTouching) {
                        val centerX = map.width / 2.0
                        val centerY = map.height / 2.0

                        val dX = touchX - centerX
                        val dY = touchY - centerY

                        val desiredVector = Pair(-dY, dX)
                        nextNode = getBestNeighborByVector(current, desiredVector)
                    } else {
                        nextNode = getBestNeighborByVector(current, currentMovementVector)
                    }
                    if (nextNode != null && current != null) {
                        targetNode = nextNode
                        currentMovementVector = Pair(
                            nextNode.point.latitude - current.point.latitude,
                            nextNode.point.longitude - current.point.longitude
                        )
                    } else {
                        withContext(Dispatchers.Main) {
                            Toast.makeText(this@MainActivity, "Глухий кут! Кінець гри.", Toast.LENGTH_SHORT).show()
                        }
                        isPlaying = false
                    }
                }

                targetNode?.let { target ->
                    val currentPos = playerMarker.position
                    val speed = 0.1

                    val newLat = currentPos.latitude + (target.point.latitude - currentPos.latitude) * speed
                    val newLon = currentPos.longitude + (target.point.longitude - currentPos.longitude) * speed

                    withContext(Dispatchers.Main) {
                        playerMarker.position = GeoPoint(newLat, newLon)
                        map.controller.setCenter(playerMarker.position)
                        map.invalidate()
                    }

                    if (abs(newLat - target.point.latitude) < 0.00001 &&
                        abs(newLon - target.point.longitude) < 0.00001) {
                        currentNode = target
                        targetNode = null

                        if (currentNode == appleNode) {
                            score++
                            updateScore(score)
                            toneGen.startTone(ToneGenerator.TONE_PROP_BEEP)

                            appleMarker?.let {
                                removeAppleWithAnimation(it)
                                appleMarker = null
                            }

                            if (score >= totalApples) {
                                gameOver()
                            } else {
                                spawnApple()
                            }
                        }
                    }
                }

                delay(25)
            }
        }
    }

    private fun getBestNeighborByVector(node: GraphNode, desiredVector: Pair<Double, Double>): GraphNode? {
        var bestNeighbor: GraphNode? = null
        var bestScore = -2.0

        val desiredMag = sqrt(desiredVector.first * desiredVector.first + desiredVector.second * desiredVector.second)
        if (desiredMag == 0.0) return node.neighbors.firstOrNull()

        val normDesired = Pair(desiredVector.first / desiredMag, desiredVector.second / desiredMag)

        for (neighbor in node.neighbors) {
            val dLat = neighbor.point.latitude - node.point.latitude
            val dLon = neighbor.point.longitude - node.point.longitude
            val mag = sqrt(dLat * dLat + dLon * dLon)

            if (mag == 0.0) continue
            val normRoad = Pair(dLat / mag, dLon / mag)

            val score = normDesired.first * normRoad.first + normDesired.second * normRoad.second

            if (score > bestScore) {
                bestScore = score
                bestNeighbor = neighbor
            }
        }
        return bestNeighbor
    }

    override fun onResume() { super.onResume(); map.onResume() }
    override fun onPause() { super.onPause(); map.onPause() }
    override fun onDestroy() { super.onDestroy(); isPlaying = false; toneGen.release() }
}