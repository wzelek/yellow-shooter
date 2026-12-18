package com.yellowshooter.app

import android.Manifest
import android.content.Context
import android.content.SharedPreferences
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.view.PreviewView
import java.util.UUID
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

class MainActivity : AppCompatActivity(), SensorEventListener {
    companion object {
        private const val RESPAWN_MS = 3000L
        private const val FIRE_COOLDOWN_MS = 350L
        private const val CV_HIT_WINDOW_MS = 220L
    }

    private data class PendingShot(
        val color: VestColor,
        val fireTs: Long,
        val areaFrac: Float,
        var victimId: String? = null,
    )

    private lateinit var prefs: SharedPreferences
    private val localId: String by lazy {
        prefs.getString("id", null) ?: UUID.randomUUID().toString().substring(0, 8).also {
            prefs.edit().putString("id", it).apply()
        }
    }

    private lateinit var model: GameModel
    private lateinit var detector: VestDetector
    private var cameraCtl: CameraController? = null
    private var cameraStarted = false
    private var net: NetManager? = null

    private lateinit var hud: HudView
    private lateinit var previewView: PreviewView
    private lateinit var modeText: TextView
    private lateinit var scoreText: TextView
    private lateinit var peersText: TextView

    private val mainHandler = Handler(Looper.getMainLooper())
    private var pendingShot: PendingShot? = null
    private val respawnRunnable = Runnable { doRespawn() }

    // practice mode: combo + accuracy
    private var practiceCombo = 0
    private var practiceShots = 0
    private var practiceHits = 0

    // motion trigger
    private var motionEnabled = false
    private var sensorManager: SensorManager? = null
    private var accelerometer: Sensor? = null
    private var motionBaseline = 0f
    private var lastMotionFire = 0L

    // ally radar (team mode)
    private var radarEnabled = true

    private val cameraPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) startCamera()
            else {
                toast("Bez kamery tryb sieciowy jest niemożliwi — wracamy do menu")
                if (model.mode != GameMode.PRACTICE) showSetupDialog()
            }
        }

    // ============================================================ lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        prefs = getSharedPreferences("ys", Context.MODE_PRIVATE)
        hud = findViewById(R.id.hud)
        previewView = findViewById(R.id.previewView)
        val fireButton: Button = findViewById(R.id.fireButton)
        val menuButton: Button = findViewById(R.id.menuButton)
        modeText = findViewById(R.id.modeText)
        scoreText = findViewById(R.id.scoreText)
        peersText = findViewById(R.id.peersText)

        detector = VestDetector()
        hud.detector = detector
        hud.onFireRequested = { tryFire() }
        hud.matchOverProvider = { matchOverBanner() }
        fireButton.setOnClickListener { tryFire() }
        menuButton.setOnClickListener { showMenu() }

        model = GameModel(localId) // placeholder until a session begins
        motionEnabled = prefs.getBoolean("motion", false)
        radarEnabled = prefs.getBoolean("radar", true)

        val savedName = prefs.getString("name", null)
        if (savedName.isNullOrBlank()) {
            showSetupDialog()
        } else {
            val savedMode = runCatching {
                GameMode.valueOf(prefs.getString("mode", "DEATHMATCH")!!)
            }.getOrDefault(GameMode.DEATHMATCH)
            beginSession(savedName, savedMode)
        }
    }

    override fun onResume() {
        super.onResume()
        hud.startLoop()
        if (motionEnabled) registerMotionSensor()
    }

    override fun onPause() {
        super.onPause()
        hud.stopLoop()
        sensorManager?.unregisterListener(this)
    }

    override fun onDestroy() {
        super.onDestroy()
        net?.stop()
        cameraCtl?.stop()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            tryFire()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    // =============================================================== session

    private fun showSetupDialog() {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 32, 48, 8)
        }
        val nameEdit = EditText(this).apply {
            hint = "Twój nick"
            setText(prefs.getString("name", "") ?: "")
            setSingleLine(true)
        }
        val modeGroup = RadioGroup(this)
        val rbDm = RadioButton(this).apply { id = 1; text = "Deathmatch — wszyscy w żółte kamizelki" }
        val rbTeam = RadioButton(this).apply { id = 2; text = "Drużyny — żółci vs czerwone (LAN)" }
        val rbPrac = RadioButton(this).apply { id = 3; text = "Trening solo (bez sieci)" }
        modeGroup.addView(rbDm)
        modeGroup.addView(rbTeam)
        modeGroup.addView(rbPrac)
        when (prefs.getString("mode", "DEATHMATCH")) {
            "TEAM" -> modeGroup.check(2)
            "PRACTICE" -> modeGroup.check(3)
            else -> modeGroup.check(1)
        }
        layout.addView(nameEdit)
        layout.addView(TextView(this).apply {
            text = "Tryb:"
            setPadding(0, 24, 0, 4)
        })
        layout.addView(modeGroup)
        layout.addView(TextView(this).apply {
            text = "Kamizelki: żółta = wróg, czerwona = sojusznik."
            setPadding(0, 16, 0, 0)
            setTextColor(0xFFAAAAAA.toInt())
        })

        AlertDialog.Builder(this)
            .setTitle("Yellow Shooter")
            .setView(layout)
            .setPositiveButton("Graj") { _, _ ->
                val name = nameEdit.text.toString().trim().ifEmpty {
                    "Gracz" + UUID.randomUUID().toString().substring(0, 4)
                }
                val mode = when (modeGroup.checkedRadioButtonId) {
                    2 -> GameMode.TEAM
                    3 -> GameMode.PRACTICE
                    else -> GameMode.DEATHMATCH
                }
                prefs.edit().putString("name", name).putString("mode", mode.name).apply()
                beginSession(name, mode)
            }
            .setCancelable(false)
            .show()
    }

    private fun beginSession(name: String, mode: GameMode) {
        model = GameModel(localId)
        model.mode = mode
        val me = model.ensureLocal(name)
        if (mode == GameMode.TEAM) me.team = model.assignTeamForNewcomer()

        net?.stop()
        net = null
        if (mode != GameMode.PRACTICE) {
            val n = NetManager(this, localId, name)
            n.listener = netListener
            n.localTeam = me.team
            net = n
        }

        hud.practiceMode = mode == GameMode.PRACTICE
        hud.clearDeath()
        mainHandler.removeCallbacks(respawnRunnable)
        pendingShot = null
        practiceCombo = 0
        practiceShots = 0
        practiceHits = 0
        updateRadarVisibility()
        previewView.visibility = if (cameraStarted) View.VISIBLE else View.GONE
        refreshTopBar()
        ensureCamera()
        net?.start()
    }

    private fun ensureCamera() {
        if (cameraStarted) return
        if (checkSelfPermission(Manifest.permission.CAMERA) == android.content.pm.PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun startCamera() {
        if (cameraStarted) return
        cameraStarted = true
        val ctl = CameraController(
            context = this,
            detector = detector,
            reticleRadiusScreen = { hud.reticleRadiusPx() },
            reticleCenterScreen = { hud.reticleCenterScreen() },
            screenSize = { hud.width to hud.height },
            wideScanEnabled = { radarEnabled && model.mode == GameMode.TEAM },
            allyColorProvider = { if (model.mode == GameMode.TEAM) VestColor.RED else null },
        )
        cameraCtl = ctl
        ctl.start(this, previewView) { err ->
            toast(err)
            cameraStarted = false
            previewView.visibility = View.GONE
        }
        previewView.visibility = View.VISIBLE
        hud.cameraBehindHud = true
    }

    // ============================================================== network

    private val netListener = object : NetManager.Listener {
        override fun onNetMsg(msg: NetMsg, fromPeerId: String) = onNetMessage(msg)

        override fun onPeerJoined(id: String, name: String) {
            if (model.hostId == localId && model.mode != GameMode.PRACTICE) {
                if (model.players[id] == null) {
                    model.players[id] = PlayerState(id, name, model.assignTeamForNewcomer())
                }
                refreshTopBar()
            }
        }

        override fun onPeerLeft(id: String) {
            if (model.hostId == localId) {
                model.players.remove(id)
                refreshTopBar()
            }
        }

        override fun onHostChanged(hostId: String?) {
            model.hostId = hostId
            net?.localTeam = model.local()?.team
            refreshTopBar()
        }

        override fun buildRoster(): NetMsg.Roster? = buildRosterMsg()

        override fun onNetError(reason: String) = toast(reason)
    }

    private fun buildRosterMsg(): NetMsg.Roster? {
        if (model.hostId != localId) return null
        val entries = model.players.values.map { p ->
            RosterEntry(
                p.id, p.name,
                p.team?.let { if (it == VestColor.YELLOW) "Y" else "R" } ?: "-",
                p.kills, p.score, p.deaths, p.alive,
            )
        }
        return NetMsg.Roster(localId, model.mode.netName(), model.targetScore, entries)
    }

    private fun onNetMessage(msg: NetMsg) {
        when (msg) {
            is NetMsg.Hello -> { /* peer bookkeeping is done inside NetManager */ }
            is NetMsg.Roster -> applyRoster(msg)
            is NetMsg.Shot -> onShot(msg)
            is NetMsg.Ack -> onAck(msg)
            is NetMsg.KillReq -> onKillReq(msg)
            is NetMsg.Kill -> onKill(msg)
            is NetMsg.Respawn -> {
                model.applyRespawn(msg.id)
                refreshTopBar()
            }
            is NetMsg.Restart -> {
                mainHandler.removeCallbacks(respawnRunnable)
                model.applyRestart()
                hud.clearDeath()
                pendingShot = null
                toast("Restart meczu")
                refreshTopBar()
            }
        }
    }

    private fun applyRoster(r: NetMsg.Roster) {
        model.hostId = r.hostId
        val newMode = GameMode.fromNetName(r.mode)
        if (newMode != GameMode.PRACTICE && model.mode != newMode) {
            model.mode = newMode
            hud.practiceMode = false
        }
        model.targetScore = r.targetScore
        val next = LinkedHashMap<String, PlayerState>()
        for (e in r.entries) {
            next[e.id] = PlayerState(
                e.id, e.name,
                when (e.team) {
                    "Y" -> VestColor.YELLOW
                    "R" -> VestColor.RED
                    else -> null
                },
                kills = e.kills,
                score = e.score,
                deaths = e.deaths,
                alive = e.alive,
            )
        }
        model.players[localId]?.lastFireTs?.let { next[localId]?.lastFireTs = it }
        model.players.clear()
        model.players.putAll(next)
        model.ensureLocal(net?.localName ?: "Gracz")
        model.local()?.let { net?.localTeam = it.team }
        updateRadarVisibility()
        refreshTopBar()
    }

    /** Victim side: a shot was fired at a vest color I might be wearing. */
    private fun onShot(msg: NetMsg.Shot) {
        val me = model.local() ?: return
        if (!me.alive || model.matchOver) return
        val wallNow = System.currentTimeMillis()
        if (abs(wallNow - msg.ts) > 1500) return
        val shotColor = if (msg.color == "Y") VestColor.YELLOW else VestColor.RED
        if (shotColor != model.wearColor(me)) return
        net?.broadcast(NetMsg.Ack(localId, msg.shooterId, System.currentTimeMillis()))
    }

    /** Shooter side: a matching victim confirmed the hit (first ACK wins). */
    private fun onAck(msg: NetMsg.Ack) {
        val ps = pendingShot ?: return
        if (msg.shooterId != localId || ps.victimId != null) return
        ps.victimId = msg.victimId
        hud.showHitMarker()
        vibrate(40)
        if (model.hostId == localId) {
            processKillReq(localId, msg.victimId, SystemClock.elapsedRealtime(), ps.areaFrac)
        } else {
            // host picks it up over its data channel (mesh broadcast)
            val areaX = (ps.areaFrac * 1000).toInt()
            net?.broadcast(NetMsg.KillReq(localId, msg.victimId, System.currentTimeMillis(), areaX))
        }
    }

    /** Host side: validate and publish a kill. [nowMono] is the host's own monotonic clock. */
    private fun onKillReq(msg: NetMsg.KillReq) {
        if (model.hostId != localId) return
        processKillReq(msg.killerId, msg.victimId, SystemClock.elapsedRealtime(), msg.areaFracX / 1000f)
    }

    private fun processKillReq(killerId: String, victimId: String, nowMono: Long, areaFrac: Float) {
        if (model.hostId != localId) return
        if (model.validateKill(killerId, victimId, nowMono) != null) return
        val res = model.applyKill(killerId, victimId, nowMono, areaFrac)
        net?.broadcast(NetMsg.Kill(killerId, victimId, System.currentTimeMillis(), (areaFrac * 1000).toInt()))
        if (res != null) onKillApplied(killerId, victimId, res)
    }

    private fun onKill(msg: NetMsg.Kill) {
        val v = model.players[msg.victimId] ?: return
        if (!v.alive) return // duplicate delivery
        val res = model.applyKill(msg.killerId, msg.victimId, SystemClock.elapsedRealtime(), msg.areaFracX / 1000f)
        if (res != null) onKillApplied(msg.killerId, msg.victimId, res)
    }

    private fun onKillApplied(killerId: String, victimId: String, res: KillResult?) {
        val killerName = model.players[killerId]?.name ?: "?"
        val victimName = model.players[victimId]?.name ?: "?"
        val now = SystemClock.elapsedRealtime()
        if (res?.firstBlood == true) {
            hud.addFeed("FIRST BLOOD — $killerName", HudView.COLOR_YELLOW)
            if (killerId == localId) hud.announce("FIRST BLOOD")
        }
        when {
            victimId == localId -> {
                recordLifetimeDeath()
                hud.setDeath(killerName, now + RESPAWN_MS)
                vibrate(250)
                mainHandler.removeCallbacks(respawnRunnable)
                mainHandler.postDelayed(respawnRunnable, RESPAWN_MS)
            }
            killerId == localId -> {
                val points = res?.points ?: 1
                hud.addFeed("Zabiłeś $victimName +$points pkt", HudView.COLOR_GREEN)
                hud.floatText(
                    if (res?.bonus == KillBonus.LONG_RANGE) "+$points LONG RANGE!" else "+$points",
                    HudView.COLOR_GREEN,
                )
                if (res != null) {
                    recordLifetimeKill(res)
                    res.streakAnnouncement?.let { ann ->
                        hud.announce(ann)
                        vibrate(90)
                    }
                }
            }
            else -> hud.addFeed("$killerName zabił $victimName", HudView.COLOR_SOFT_WHITE)
        }
        refreshTopBar()
        if (model.matchOver) {
            hud.floatText(matchOverBanner() ?: "KONIEC MECZU", HudView.COLOR_YELLOW)
        }
    }

    private fun recordLifetimeKill(res: KillResult) {
        prefs.edit()
            .putInt("xpTotal", prefs.getInt("xpTotal", 0) + res.xp)
            .putInt("totalKills", prefs.getInt("totalKills", 0) + 1)
            .putInt("bestStreakEver", maxOf(prefs.getInt("bestStreakEver", 0), res.streak))
            .apply()
    }

    private fun recordLifetimeDeath() {
        prefs.edit()
            .putInt("totalDeaths", prefs.getInt("totalDeaths", 0) + 1)
            .apply()
    }

    private fun doRespawn() {
        if (model.local()?.alive == true) return
        model.applyRespawn(localId)
        hud.clearDeath()
        net?.broadcast(NetMsg.Respawn(localId))
        refreshTopBar()
    }

    // ================================================================ firing

    private fun tryFire() {
        val now = SystemClock.elapsedRealtime()
        if (model.mode == GameMode.PRACTICE) {
            practiceFire(now)
            return
        }
        val me = model.local() ?: return
        if (!me.alive || model.matchOver) return
        if (now - me.lastFireTs < FIRE_COOLDOWN_MS) return
        me.lastFireTs = now
        hud.triggerShot()
        vibrate(30)

        val hit = detector.hitWithin(CV_HIT_WINDOW_MS, now)
        if (hit == null) {
            hud.floatText("BRAK KAMIZELKI W CELOWNIKU", HudView.COLOR_SOFT_WHITE)
            return
        }
        if (model.mode == GameMode.TEAM && hit.color == model.wearColor(me)) {
            hud.floatText("TO PRZYJACIEL!", HudView.COLOR_RED)
            return
        }
        pendingShot = PendingShot(hit.color, now, hit.areaFrac)
        // wire timestamps use the wall clock: elapsedRealtime differs per device
        net?.broadcast(NetMsg.Shot(localId, hit.color.name, (hit.areaFrac * 1000).toInt(), System.currentTimeMillis()))
        mainHandler.postDelayed({
            val ps = pendingShot ?: return@postDelayed
            if (ps.victimId == null && ps.fireTs == now) {
                hud.floatText("UDANE, ALE NIKT SIĘ NIE PRZYZNAŁ", HudView.COLOR_SOFT_WHITE)
            }
            pendingShot = null
        }, 500)
    }

    private fun practiceFire(now: Long) {
        val me = model.local() ?: return
        if (model.matchOver) return
        if (now - me.lastFireTs < 300) return
        me.lastFireTs = now
        practiceShots++
        hud.triggerShot()
        vibrate(25)

        val c = hud.reticleCenterScreen()
        val target = hud.targetAt(c.x, c.y)
        if (target != null) {
            if (target.color == VestColor.YELLOW) {
                practiceHits++
                practiceCombo++
                var points = 1
                if (practiceCombo % 5 == 0) {
                    points++ // combo bonus every 5th hit
                    hud.announce("COMBO x$practiceCombo!")
                }
                me.kills++
                me.score += points
                hud.addFeed("Cel zestrzelony +$points (combo x$practiceCombo)", HudView.COLOR_GREEN)
                hud.floatText("+$points", HudView.COLOR_GREEN)
            } else {
                practiceCombo = 0
                me.kills = max(0, me.kills - 1)
                me.score = max(0, me.score - 1)
                hud.addFeed("To sojusznik! -1", HudView.COLOR_RED)
                hud.floatText("-1", HudView.COLOR_RED)
            }
            hud.respawnTarget(target)
        } else {
            val hit = detector.hitWithin(CV_HIT_WINDOW_MS, now)
            if (hit != null) {
                practiceHits++
                practiceCombo++
                me.kills++
                me.score++
                hud.addFeed("Kamizelka w kamerze! +1 (combo x$practiceCombo)", HudView.COLOR_GREEN)
                hud.floatText("+1", HudView.COLOR_GREEN)
                if (practiceCombo % 5 == 0) hud.announce("COMBO x$practiceCombo!")
            } else {
                practiceCombo = 0
                hud.floatText("PUDŁO", HudView.COLOR_SOFT_WHITE)
            }
        }
        if (me.score >= model.targetScore) model.matchOver = true
        refreshTopBar()
    }

    // ================================================================== UI

    private fun matchOverBanner(): String? {
        if (!model.matchOver) return null
        return if (model.mode == GameMode.TEAM) {
            val y = model.teamScore(VestColor.YELLOW)
            val r = model.teamScore(VestColor.RED)
            val winner = if (y >= r) "ŻÓŁCI" else "CZERWONI"
            "KONIEC MECZU — wygrywają $winner ($y:$r)"
        } else {
            val top = model.leaderboard().firstOrNull() ?: return "KONIEC MECZU"
            "KONIEC MECZU — wygrywa ${top.name} (${top.score} pkt)"
        }
    }

    private fun refreshTopBar() {
        modeText.text = when (model.mode) {
            GameMode.DEATHMATCH -> "DEATHMATCH"
            GameMode.TEAM -> "DRUŻYNY"
            GameMode.PRACTICE -> "TRENING"
        }
        val me = model.local()
        val level = Ranks.levelForXp(prefs.getInt("xpTotal", 0))
        val rank = "${Ranks.titleForLevel(level)} Lv.$level"
        scoreText.text = when (model.mode) {
            GameMode.TEAM -> {
                val y = model.teamScore(VestColor.YELLOW)
                val r = model.teamScore(VestColor.RED)
                "ŻÓŁCI $y : $r CZERWONI · cel: ${model.targetScore}"
            }
            GameMode.PRACTICE -> {
                val acc = if (practiceShots > 0) (practiceHits * 100 / practiceShots) else 0
                "Punkty ${me?.score ?: 0} · Combo x$practiceCombo · Trafniość $acc% · cel: ${model.targetScore}"
            }
            else -> {
                val top = model.leaderboard().firstOrNull()
                if (me != null && top != null && top.id == me.id) {
                    "Ty ${me.score} pkt · $rank — prowadzisz! · cel: ${model.targetScore}"
                } else {
                    "Ty ${me?.score ?: 0} pkt · $rank · lider: ${top?.name ?: "-"} ${top?.score ?: 0} · cel: ${model.targetScore}"
                }
            }
        }
        peersText.text = "${model.players.size} gr." + (if (model.hostId == localId) " (host)" else "")
    }

    private fun showMenu() {
        val isHost = model.hostId == localId
        val mp = model.mode != GameMode.PRACTICE
        val opts = ArrayList<String>()
        opts.add("Tablica wyników")
        opts.add("Strzelanie ruchem (shake): ${if (motionEnabled) "WŁ" else "WYŁ"}")
        opts.add("Radar sojuszników: ${if (radarEnabled) "WŁ" else "WYŁ"}")
        if (isHost && mp) opts.add("Restart meczu")
        if (isHost && mp) {
            opts.add("Tryb: ${if (model.mode == GameMode.TEAM) "Drużyny (przełącz na DM)" else "Deathmatch (przełącz na Drużyny)"}")
        }
        opts.add("Nowa gra / zmień tryb")

        AlertDialog.Builder(this)
            .setTitle("Menu")
            .setItems(opts.toTypedArray()) { _, which ->
                when {
                    which == 0 -> showScoreboard()
                    which == 1 -> {
                        setMotionEnabled(!motionEnabled)
                        toast("Strzelanie ruchem: ${if (motionEnabled) "WŁĄCZONE (gwałtowny ruch telefonem)" else "wyłączone"}")
                    }
                    which == 2 -> {
                        radarEnabled = !radarEnabled
                        prefs.edit().putBoolean("radar", radarEnabled).apply()
                        updateRadarVisibility()
                        if (model.mode != GameMode.TEAM) {
                            toast("Radar sojuszników działa w trybie Drużyny")
                        }
                    }
                    else -> {
                        val label = opts[which]
                        when {
                            label == "Restart meczu" -> hostRestart()
                            label.startsWith("Tryb:") -> hostToggleMode()
                            label == "Nowa gra / zmień tryb" -> showSetupDialog()
                        }
                    }
                }
            }
            .show()
    }

    private fun updateRadarVisibility() {
        hud.radarEnabled = radarEnabled && model.mode == GameMode.TEAM
    }

    private fun showScoreboard() {
        val sb = StringBuilder()
        for (p in model.leaderboard()) {
            val dot = when (p.team) {
                VestColor.YELLOW -> "🟡 "
                VestColor.RED -> "🔴 "
                null -> "⚪ "
            }
            sb.append(dot).append(p.name)
            if (p.id == localId) sb.append(" (Ty)")
            sb.append("  ·  ").append(p.score).append(" pkt")
            sb.append("  ·  ").append(p.kills).append(" zab. / ").append(p.deaths).append(" śm.")
            if (p.streak >= 2) sb.append("  ·  seria x${p.streak}")
            if (!p.alive) sb.append("  ·  eliminacja")
            sb.append('\n')
        }
        AlertDialog.Builder(this)
            .setTitle("Wyniki")
            .setMessage(sb.toString().trim())
            .setPositiveButton("OK", null)
            .show()
    }

    private fun hostRestart() {
        model.applyRestart()
        hud.clearDeath()
        mainHandler.removeCallbacks(respawnRunnable)
        pendingShot = null
        net?.broadcast(NetMsg.Restart(localId))
        buildRosterMsg()?.let { net?.broadcast(it) }
        toast("Restart meczu")
        refreshTopBar()
    }

    private fun hostToggleMode() {
        model.mode = if (model.mode == GameMode.TEAM) GameMode.DEATHMATCH else GameMode.TEAM
        model.resetTeamsIfModeChanged()
        if (model.mode == GameMode.TEAM) {
            // deterministic alternating assignment by id
            val sorted = model.players.values.sortedBy { it.id }
            sorted.forEachIndexed { i, p -> p.team = if (i % 2 == 0) VestColor.YELLOW else VestColor.RED }
        }
        model.applyRestart()
        hud.clearDeath()
        mainHandler.removeCallbacks(respawnRunnable)
        net?.broadcast(NetMsg.Restart(localId))
        buildRosterMsg()?.let { net?.broadcast(it) }
        updateRadarVisibility()
        refreshTopBar()
    }

    // =============================================================== motion

    private fun setMotionEnabled(enabled: Boolean) {
        motionEnabled = enabled
        prefs.edit().putBoolean("motion", enabled).apply()
        if (enabled) registerMotionSensor() else sensorManager?.unregisterListener(this)
    }

    private fun registerMotionSensor() {
        if (sensorManager == null) {
            sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        }
        accelerometer = sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        accelerometer?.let { sensorManager?.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (!motionEnabled || event.sensor.type != Sensor.TYPE_ACCELEROMETER) return
        val x = event.values[0]
        val y = event.values[1]
        val z = event.values[2]
        val mag = sqrt(x * x + y * y + z * z)
        if (motionBaseline == 0f) motionBaseline = mag
        motionBaseline += (mag - motionBaseline) * 0.05f
        val spike = mag - motionBaseline
        val now = SystemClock.elapsedRealtime()
        if (spike > 13f && now - lastMotionFire > 700) {
            lastMotionFire = now
            tryFire()
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    // =============================================================== helper

    private fun vibrate(ms: Long) {
        try {
            @Suppress("DEPRECATION")
            val v = getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            if (v.hasVibrator()) {
                v.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
            }
        } catch (_: Exception) {
        }
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}