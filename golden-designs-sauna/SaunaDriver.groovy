/**
 * Copyright 2026 chrismartino
 * Licensed under the Apache License, Version 2.0: http://www.apache.org/licenses/LICENSE-2.0
 * Distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND.
 *
 * WARNING: this driver can switch on a sauna heater. Use it at your own risk. It is not affiliated with or
 * endorsed by Golden Designs or Tuya, and it is no substitute for the sauna's own safety cutoffs.
 * Tested on one sauna only (JCKZ-01-C-30 controller, Fahrenheit).
 *
 * Version 1.0.1
 *
 * Golden Designs Sauna (Tuya protocol 3.5), local control, no cloud.
 *
 * Talks to the sauna controller (JCKZ-01-C-30 board, Smart Life/Tuya module) over TCP 6668.
 * Protocol 3.5 = 6699 frames, AES-128-GCM, session key negotiation. GCM is implemented by hand
 * below because Hubitat's sandbox blocks GCMParameterSpec.
 *
 * Data points (observed on the device, see datapoints.md):
 *   101 heater power (bool)        102 bench light (bool)       103 overhead multicolor light (bool)
 *   105 session timer, minutes     107 target temperature       108 current temperature
 *   110 red light (bool)           111 overhead color name (string; write via setLightColor)
 *   109 unknown (logged only)
 *
 * SAFETY RULES BUILT IN
 *  - Heater ON is refused unless the "Allow heater ON" preference is enabled.
 *  - Heater ON is sent exactly once per command: never retried, never queued, never sent on
 *    reconnect, hub reboot, preference save or driver update.
 *  - Heater OFF is always allowed, and is retried until the sauna confirms it, across reconnects, reboots and updates.
 *  - Setpoints above the max temperature are rejected (never above 150 F / 65 C, or 60 minutes). The heater is
 *    switched off when the session limit is reached, or if the panel setpoint or measured temperature exceeds the max.
 *  - A one-minute watchdog restarts the connection and these checks if a driver update or an error stopped them.
 *  - The sauna's own timer and high-limit cutoff stay in charge; nothing here bypasses them.
 */
import groovy.transform.Field

@Field static java.util.concurrent.ConcurrentHashMap SESS = new java.util.concurrent.ConcurrentHashMap()
@Field static java.util.concurrent.ConcurrentHashMap RXBUF = new java.util.concurrent.ConcurrentHashMap()
// Hot-path runtime values live here, NOT in `state`: parse() and the scheduled handlers run on different
// threads and concurrent writes to `state` can overwrite each other (lost updates).
@Field static java.util.concurrent.ConcurrentHashMap RT = new java.util.concurrent.ConcurrentHashMap()

metadata {
    definition(name: "Golden Designs Sauna (Tuya 3.5)", namespace: "chrismartino", author: "chrismartino", importUrl: "https://raw.githubusercontent.com/chrismartino/hubitat/main/golden-designs-sauna/SaunaDriver.groovy") {
        capability "Switch"
        capability "TemperatureMeasurement"
        capability "ThermostatHeatingSetpoint"
        capability "Refresh"
        capability "Initialize"
        capability "Sensor"
        attribute "healthStatus", "string"          // online | offline | connecting
        attribute "sessionRemaining", "number"      // minutes left on the sauna's own timer (DP 105)
        attribute "sessionElapsedMinutes", "number" // how long the heater has been on, as seen by this driver
        attribute "sessionLimitMinutes", "number"
        attribute "lightColor", "string"            // overhead light color name (DP 111)
        attribute "startBlocked", "string"          // name of the blocked hub mode, or "none" when starting is allowed
        attribute "alert", "string"
        command "reconnect"
        command "startHeater"
        command "selfTest"
        command "setLightColor", [[name: "color*", type: "ENUM", constraints: ["Red", "Orange", "Pink", "Scroll", "White", "Purple", "Blue", "Cyan", "Green", "Yellow"], description: "Overhead light color (DP 111). The overhead light must be on."]]
        command "setSessionTimer", [[name: "minutes*", type: "NUMBER", description: "Panel timer in minutes (5 to the maximum session length). Heater must be on."]]
    }
    preferences {
        input name: "ip", type: "text", title: "Sauna IP address", required: true
        input name: "devId", type: "text", title: "Tuya device ID", required: true
        input name: "localKey", type: "password", title: "Tuya local key", required: true
        input name: "protocolVersion", type: "enum", title: "Protocol version", options: ["3.5"], defaultValue: "3.5", description: "Only 3.5 is implemented"
        input name: "maxTemp", type: "number", title: "Maximum temperature allowed (blank = the ceiling; cannot exceed 150 °F or 65 °C)"
        input name: "maxSessionMinutes", type: "number", title: "Maximum session length (minutes, cannot exceed 60)", defaultValue: 60
        input name: "tempUnit", type: "enum", title: "Temperature unit shown by the sauna (required before the heater can be started)", options: ["F", "C"], required: true
        input name: "exposeAssistantDevices", type: "bool", title: "Create the \"Sauna Temperature\" sensor and the off-only \"Sauna Heater\" switch for voice assistants and other apps (Alexa, Google Home, HomeKit...). Never share the main Sauna device itself: it carries the heater switch.", defaultValue: true
        input name: "blockedModes", type: "text", title: "Refuse heater ON commands while the hub is in these modes (comma-separated mode names, e.g. Vacation). Does not affect the sauna's own panel.", required: false
        input name: "allowHeaterOn", type: "bool", title: "Allow heater ON commands (leave OFF until you are ready to test)", defaultValue: false
        input name: "pollSeconds", type: "number", title: "Poll / keep-alive interval (10 to 60 seconds)", defaultValue: 15
        input name: "logEnable", type: "bool", title: "Debug logging", defaultValue: false
    }
}

// ---------- hard limits ----------
// Preferences can lower these limits but never raise them. 150 F is 65.6 C, rounded down to 65.
private int tempLimit() {
    int cap = (tempUnit == "C") ? 65 : 150
    return Math.min(intPref(maxTemp, cap), cap)
}
private int sessionLimit() { return Math.min(intPref(maxSessionMinutes, 60), 60) }
private int pollInterval() { return Math.max(10, Math.min(intPref(pollSeconds, 15), 60)) }
// Only a blank preference falls back to the default; 0 is a real (very low) limit.
private int intPref(v, int dflt) {
    String t = "${v == null ? '' : v}".trim()
    return t ? new BigDecimal(t).intValue() : dflt
}

// ---------- byte helpers ----------
private byte[] hexToBytes(String h) { return hubitat.helper.HexUtils.hexStringToByteArray(h) }
private String bytesToHex(byte[] b) { return hubitat.helper.HexUtils.byteArrayToHexString(b) }
private byte[] concat(List<byte[]> parts) {
    def out = new java.io.ByteArrayOutputStream()
    parts.each { out.write(it, 0, it.length) }
    return out.toByteArray()
}
private byte[] u32(long v) {
    return [(byte) ((v >> 24) & 0xFF), (byte) ((v >> 16) & 0xFF), (byte) ((v >> 8) & 0xFF), (byte) (v & 0xFF)] as byte[]
}
private byte[] randomBytes(int n) {
    byte[] b = new byte[n]
    try { new java.security.SecureRandom().nextBytes(b) } catch (Throwable t) {
        log.warn "SecureRandom is unavailable, using a weaker random source: ${t.message}"
        new Random().nextBytes(b)
    }
    return b
}
private byte[] slice(byte[] b, int from, int to) {
    byte[] o = new byte[to - from]
    for (int i = from; i < to; i++) o[i - from] = b[i]
    return o
}
private boolean sameBytes(byte[] a, byte[] b) {
    if (a.length != b.length) return false
    int d = 0
    for (int i = 0; i < a.length; i++) d |= (a[i] ^ b[i])
    return d == 0
}

// ---------- crypto primitives (each is the thing being tested) ----------
private byte[] hmacSha256(byte[] key, byte[] data) {
    def mac = javax.crypto.Mac.getInstance("HmacSHA256")
    mac.init(new javax.crypto.spec.SecretKeySpec(key, "HmacSHA256"))
    return mac.doFinal(data)
}
// AES-GCM implemented by hand on top of AES/ECB, because Hubitat's sandbox blocks GCMParameterSpec.
// GCM = AES-CTR + GHASH. Verified against test vectors in selfTest(); on the wire the device's
// authentication tag is the final proof (a wrong implementation fails closed).
private javax.crypto.Cipher aesEcb(byte[] key) {
    def c = javax.crypto.Cipher.getInstance("AES/ECB/NoPadding")
    c.init(javax.crypto.Cipher.ENCRYPT_MODE, new javax.crypto.spec.SecretKeySpec(key, "AES"))
    return c
}
private long beLong(byte[] b, int off) {
    long v = 0L
    for (int i = 0; i < 8; i++) {
        int idx = off + i
        long x = (idx < b.length) ? (b[idx] & 0xFF) : 0L
        v = (v << 8) | x
    }
    return v
}
private byte[] longsToBytes(long hi, long lo) {
    byte[] o = new byte[16]
    for (int i = 0; i < 8; i++) {
        o[i] = (byte) ((hi >>> (56 - 8 * i)) & 0xFF)
        o[8 + i] = (byte) ((lo >>> (56 - 8 * i)) & 0xFF)
    }
    return o
}
private long[] gmul(long xh, long xl, long yh, long yl) {
    long zh = 0L, zl = 0L, vh = yh, vl = yl
    for (int i = 0; i < 128; i++) {
        long bit = (i < 64) ? ((xh >>> (63 - i)) & 1L) : ((xl >>> (127 - i)) & 1L)
        if (bit == 1L) { zh ^= vh; zl ^= vl }
        long lsb = vl & 1L
        vl = (vl >>> 1) | ((vh & 1L) << 63)
        vh = vh >>> 1
        if (lsb == 1L) vh ^= -2233785415175766016L   // 0xE100000000000000
    }
    return [zh, zl] as long[]
}
private long[] ghashAbsorb(long yh, long yl, long hh, long hl, byte[] data) {
    for (int i = 0; i < data.length; i += 16) {
        long[] r = gmul(yh ^ beLong(data, i), yl ^ beLong(data, i + 8), hh, hl)
        yh = r[0]; yl = r[1]
    }
    return [yh, yl] as long[]
}
private byte[] ghash(byte[] h, byte[] aad, byte[] ct) {
    long hh = beLong(h, 0), hl = beLong(h, 8)
    long[] y = ghashAbsorb(0L, 0L, hh, hl, aad)
    y = ghashAbsorb(y[0], y[1], hh, hl, ct)
    long[] r = gmul(y[0] ^ ((long) aad.length * 8L), y[1] ^ ((long) ct.length * 8L), hh, hl)
    return longsToBytes(r[0], r[1])
}
private byte[] gcmCtr(javax.crypto.Cipher c, byte[] iv, byte[] data) {
    byte[] out = new byte[data.length]
    long ctr = 1L
    for (int i = 0; i < data.length; i += 16) {
        ctr = (ctr + 1L) & 0xFFFFFFFFL
        byte[] cb = concat([iv, u32(ctr)])
        byte[] ks = c.doFinal(cb)
        for (int j = 0; j < 16 && i + j < data.length; j++) out[i + j] = (byte) (data[i + j] ^ ks[j])
    }
    return out
}
private byte[] gcmTag(javax.crypto.Cipher c, byte[] iv, byte[] aad, byte[] ct) {
    byte[] h = c.doFinal(new byte[16])
    byte[] g = ghash(h, aad ?: new byte[0], ct)
    byte[] ek = c.doFinal(concat([iv, [0x00, 0x00, 0x00, 0x01] as byte[]]))
    byte[] t = new byte[16]
    for (int i = 0; i < 16; i++) t[i] = (byte) (g[i] ^ ek[i])
    return t
}
// returns ciphertext || 16-byte tag
private byte[] gcmEncrypt(byte[] key, byte[] iv, byte[] aad, byte[] pt) {
    def c = aesEcb(key)
    byte[] ct = gcmCtr(c, iv, pt)
    return concat([ct, gcmTag(c, iv, aad, ct)])
}
// input ciphertext || tag; throws if the tag does not verify
private byte[] gcmDecrypt(byte[] key, byte[] iv, byte[] aad, byte[] ctTag) {
    if (ctTag.length < 16) throw new Exception("too short for a GCM tag")
    def c = aesEcb(key)
    byte[] ct = slice(ctTag, 0, ctTag.length - 16)
    byte[] tag = slice(ctTag, ctTag.length - 16, ctTag.length)
    if (!sameBytes(tag, gcmTag(c, iv, aad, ct))) throw new Exception("GCM authentication tag mismatch")
    return gcmCtr(c, iv, ct)
}

def selfTest() {
    def res = []
    try {
        def h = bytesToHex(hmacSha256("key".getBytes("UTF-8"), "The quick brown fox jumps over the lazy dog".getBytes("UTF-8"))).toLowerCase()
        res << ("HMAC-SHA256: " + (h == "f7bc83f430538424b13298e6aa6fb143ef4d59a14946175997479dbc2d1a3cd8" ? "PASS" : "WRONG RESULT " + h))
    } catch (Throwable t) { res << "HMAC-SHA256: FAIL ${t.class.name}: ${t.message}" }
    try {
        def vecs = [
        [key: "00000000000000000000000000000000", iv: "000000000000000000000000", aad: "", pt: "00000000000000000000000000000000", out: "0388dace60b6a392f328c2b971b2fe78ab6e47d42cec13bdf53a67b21257bddf"],
        [key: "000102030405060708090a0b0c0d0e0f", iv: "000102030405060708090a0b", aad: "000102030405060708090a0b0c0d", pt: "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f2021222324252627", out: "936da5cd621ef15343db6b813aae7e07a33708f547f8ebe1fe38eb360859bc73a585f9d4d0a591c4912a74aed08e9ad5db4b348620cbce72"],
        [key: "101112131415161718191a1b1c1d1e1f", iv: "6465666768696a6b6c6d6e6f", aad: "00000001000000030000002c0000", pt: "78787878787878787878787878787878787878787878787878787878787878787878787878787878787878787878787878787878787878787878787878787878787878787878787878787878787878787878787878787878787878787878787878787878", out: "f83bf3b0b9606bc416b5ee4200f199b88c5f19731e30480b278206b0fa718c36ae7d2810e203ba14fcadb00ff410da2b6f943801c74dd982e968c17a5af75932ea1536d87330c79ec8ceb9c5abf65299e51973ddc9da327adac8a7f190bab0a269182f0610f9d368227e68b0261cfac2096f99ac"]
    ]
        int ok = 0
        vecs.each { v ->
            byte[] got = gcmEncrypt(hexToBytes(v.key), hexToBytes(v.iv), hexToBytes(v.aad), hexToBytes(v.pt))
            boolean encOk = (bytesToHex(got).toLowerCase() == v.out)
            byte[] back = gcmDecrypt(hexToBytes(v.key), hexToBytes(v.iv), hexToBytes(v.aad), hexToBytes(v.out))
            boolean decOk = (bytesToHex(back).toLowerCase() == v.pt)
            if (encOk && decOk) ok++
        }
        res << ("AES-GCM (manual, library-generated vectors): " + (ok == vecs.size() ? "PASS ${ok}/${vecs.size()}" : "WRONG RESULT ${ok}/${vecs.size()}"))
        // tampered tag must be rejected
        byte[] bad = hexToBytes(vecs[1].out); bad[bad.length - 1] = (byte) (bad[bad.length - 1] ^ 1)
        boolean rejected = false
        try { gcmDecrypt(hexToBytes(vecs[1].key), hexToBytes(vecs[1].iv), hexToBytes(vecs[1].aad), bad) } catch (Throwable t) { rejected = true }
        res << ("AES-GCM rejects tampered tag: " + (rejected ? "PASS" : "FAIL"))
    } catch (Throwable t) { res << "AES-GCM: FAIL ${t.class.name}: ${t.message}" }
    try {
        def sk = interfaces.rawSocket
        res << ("rawSocket interface: " + (sk != null ? "available" : "NULL"))
    } catch (Throwable t) { res << "rawSocket: FAIL ${t.class.name}: ${t.message}" }
    for (int i = 0; i < res.size(); i++) log.info "selfTest: ${res[i]}"
    sendEvent(name: "alert", value: "selfTest: " + res.join(" | "))
}


// =====================================================================================
//  Lifecycle
// =====================================================================================
def installed() { log.info "installed"; }

def uninstalled() {
    unschedule()
    closeSocketQuietly()
}

def updated() {
    log.info "preferences saved"
    List modes = (location.modes ?: []).collect { "${it.name}".toString().toLowerCase() }
    List unknown = modes ? blockedModeList().findAll { !modes.contains(it.toLowerCase()) } : []
    if (unknown) raise("Blocked modes not found on this hub, so they block nothing: ${unknown.join(', ')}")
    // NOTE: reconnecting never sends any command. Heater ON is never sent from here.
    initialize()
}

def initialize() {
    dbg "initialize()"
    unschedule()
    closeSocketQuietly()
    rtSet("stage", "idle")
    rtSet("retry", 0)
    // Saved copies outlive a reboot or driver update, which wipe the values in memory.
    if (state.heaterOnAt && !rtGet("heaterOnAt")) rtSet("heaterOnAt", state.heaterOnAt)
    if (state.pendingOff) rtSet("pendingOff", true)
    ensureChildren()
    updateBlockState()
    runEvery1Minute("refreshBlockState")
    sendEvent(name: "sessionLimitMinutes", value: sessionLimit())
    if ((protocolVersion ?: "3.5") != "3.5") { log.error "Only protocol 3.5 is implemented"; return }
    if (!configured()) {
        log.error "Set the IP address, device ID and local key (exactly 16 characters) in preferences"
        sendEvent(name: "healthStatus", value: "offline")
        return
    }
    runIn(2, "connectDevice")
    if (rtGet("heaterOnAt")) runIn(20, "sessionCheck")     // keep enforcing the session limit
    if (rtGet("pendingOff")) runIn(30, "attemptOff")
}

private boolean configured() { return ip && devId && localKey && localKey.getBytes("UTF-8").length == 16 }

// A driver update wipes the values in memory without calling initialize(). Returns true if that had happened.
private boolean restartIfWiped() {
    if (rtGet("stage") != null) return false
    log.warn "driver was updated or restarted: reconnecting"
    initialize()
    return true
}

// Runs every minute whatever the connection is doing. The name is kept from 1.0.0, so that version's schedule
// also restarts the driver right after updating.
def refreshBlockState() {
    if (restartIfWiped()) return
    updateBlockState()
    if (rtGet("heaterOnAt")) runIn(1, "sessionCheck")
    if (rtGet("stage") == "ready" && now() - lastRx() > pollInterval() * 4000L) disconnect("polling had stopped")
}

def reconnect() { initialize() }

def refresh() {
    if (rtGet("stage") == "ready") queryStatus() else log.warn "refresh: not connected (stage ${rtGet("stage")})"
}

// =====================================================================================
//  Commands
// =====================================================================================
// The standard Switch on() is deliberately inert, so a voice assistant, dashboard or rule that is handed this
// device cannot start the heater. Start it deliberately with the custom startHeater command instead.
def on() {
    log.warn "Standard on() ignored: the heater is started only with the startHeater command or at the panel"
    raise("Heater ON ignored: use the startHeater command or the panel")
}

def startHeater() {
    if (!allowHeaterOn) {
        raise("Heater ON refused: 'Allow heater ON commands' is disabled in preferences")
        return
    }
    String bm = blockedModeNow()
    if (bm) { raise("Heater ON refused: the hub is in '${bm}' mode, which is blocked in the driver preferences"); return }
    if (!tempUnit) { raise("Heater ON refused: choose the sauna's temperature unit in preferences"); return }
    if (rtGet("pendingOff")) { raise("Heater ON refused: a heater OFF is still waiting to be confirmed"); return }
    if (rtGet("stage") != "ready") { raise("Heater ON refused: sauna is not connected (${rtGet("stage")})"); return }
    def sp = dpsMap().get("107")
    if (sp == null) { raise("Heater ON refused: target temperature not known yet"); return }
    int limit = tempLimit()
    if ((sp as int) > limit) { raise("Heater ON refused: panel setpoint ${sp} is above the maximum ${limit}"); return }
    def temp = dpsMap().get("108")
    if (temp != null && (temp as int) > limit) { raise("Heater ON refused: measured temperature ${temp} is above the maximum ${limit}"); return }
    rtSet("lastOnCmdAt", now())
    log.warn "HEATER ON command sent (single attempt, never retried)"
    sendDps(["101": true])
}

def off() { turnOffHeater("off command") }

def setHeatingSetpoint(temperature) {
    if (temperature == null) { raise("Setpoint refused: no value"); return }
    if (!tempUnit) { raise("Setpoint refused: choose the sauna's temperature unit in preferences"); return }
    int t
    try { t = Math.round(temperature as BigDecimal) as int } catch (Throwable e) { raise("Setpoint refused: '${temperature}' is not a number"); return }
    int limit = tempLimit()
    if (t > limit) { raise("Setpoint ${t} refused: above the maximum ${limit}"); return }
    if (t < 1) { raise("Setpoint ${t} refused"); return }
    if (rtGet("stage") != "ready") { raise("Setpoint refused: sauna is not connected (${rtGet("stage")})"); return }
    log.info "setting target temperature to ${t}"
    sendDps(["107": t])
    runIn(3, "queryStatus")
}

// Panel timer (DP 105). The panel only accepts a new timer while the heater is on. It never starts the
// heater. It is capped at the time left in the session, so the panel's countdown stays a backstop for the limit.
def setSessionTimer(minutes) {
    if (minutes == null) { raise("Timer refused: no value"); return }
    int m
    try { m = Math.round(minutes as BigDecimal) as int } catch (Throwable e) { raise("Timer refused: '${minutes}' is not a number"); return }
    int limit = sessionLimit()
    if (m < 5) { raise("Timer ${m} refused: the panel's minimum is 5"); return }
    if (m > limit) { raise("Timer ${m} refused: above the maximum session length ${limit}"); return }
    if (rtGet("stage") != "ready") { raise("Timer refused: sauna is not connected (${rtGet("stage")})"); return }
    if (dpsMap().get("101") != true) { raise("Timer refused: the heater is not on"); return }
    int left = limit - (rtGet("heaterOnAt") ? (now() - (rtGet("heaterOnAt") as long)).intdiv(60000) as int : 0)
    if (left < 5) { raise("Timer refused: less than 5 minutes left in the session"); return }
    if (m > left) { log.info "timer shortened from ${m} to the ${left} min left in the session"; m = left }
    log.info "setting panel timer to ${m} min"
    sendDps(["105": m])
    runIn(3, "queryStatus")
}

// Overhead light color (DP 111). Only the ten names observed on the device are accepted.
@Field static final List LIGHT_COLORS = ["Red", "Orange", "Pink", "Scroll", "White", "Purple", "Blue", "Cyan", "Green", "Yellow"]

def setLightColor(color) {
    String c = LIGHT_COLORS.find { it.equalsIgnoreCase("${color}".trim()) }
    if (c == null) { raise("Color refused: '${color}' is not one of ${LIGHT_COLORS.join(', ')}"); return }
    if (rtGet("stage") != "ready") { raise("Color refused: sauna is not connected (${rtGet("stage")})"); return }
    if (dpsMap().get("103") != true) { raise("Color refused: the overhead light is not on"); return }
    log.info "setting overhead color to ${c}"
    sendDps(["111": c])
    runIn(3, "queryStatus")
}

// Child light switches call these
// The Sauna Heater child mirrors the real heater (on while it runs, off otherwise), so an assistant sees "on"
// and actually sends "off". Turning the child on never starts anything.
private void mirrorHeaterChild() {
    def sd = getChildDevice("${device.deviceNetworkId}-stop")
    if (sd) {
        String v = (device.currentValue("switch") == "on") ? "on" : "off"
        if ("${sd.currentValue("switch")}" != v) sd.sendEvent(name: "switch", value: v)
    }
}

def componentOn(cd) {
    if (cd?.deviceNetworkId?.endsWith("-stop")) {
        // The "Sauna Heater" switch is off-only. It can never start anything.
        log.warn "Sauna Heater switch: ON ignored (this switch can only turn the heater off)"
        mirrorHeaterChild()
        return
    }
    setLight(cd, true)
}
def componentOff(cd) {
    if (cd?.deviceNetworkId?.endsWith("-stop")) {
        log.warn "Sauna Heater switch turned off: switching the heater off"
        turnOffHeater("Sauna Heater switch (voice assistant)")   // the child follows the real heater state
        return
    }
    setLight(cd, false)
}
def componentRefresh(cd) { refresh() }

private void setLight(cd, boolean v) {
    String dp = childDp(cd)
    if (dp == null) { log.warn "unknown child ${cd?.deviceNetworkId}"; return }
    if (rtGet("stage") != "ready") { raise("Light command refused: sauna is not connected (${rtGet("stage")})"); return }
    log.info "light ${dp} -> ${v}"
    sendDps([(dp): v])
    runIn(3, "queryStatus")
}

// =====================================================================================
//  Heater OFF (safety path): always allowed, repeated until confirmed, survives reconnects, reboots and updates
// =====================================================================================
def turnOffHeater(String why) {
    log.warn "Heater OFF requested: ${why}"
    restartIfWiped()
    rtSet("pendingOff", true)
    state.pendingOff = true
    rtSet("offAttempts", 0)
    rtSet("offSentAt", null)
    rtSet("offRequestedAt", now())
    rtSet("offWarned", false)
    if (rtGet("stage") == "idle") runIn(1, "connectDevice")     // do not wait out a long reconnect delay
    attemptOff()
}

def attemptOff() {
    if (restartIfWiped()) return
    if (!rtGet("pendingOff")) return
    if (rtGet("stage") != "ready") {
        // Not connected: OFF stays pending and onReady() sends it.
        runIn(30, "attemptOff")
        if (!rtGet("offRequestedAt")) rtSet("offRequestedAt", now())
        if (!rtGet("offWarned") && now() - (rtGet("offRequestedAt") as long) >= 60000L) {
            rtSet("offWarned", true)
            raise("HEATER OFF NOT SENT YET: the sauna is not connected. Still trying. Turn it off at the sauna panel.")
        }
        return
    }
    int n = (rtGet("offAttempts") ?: 0) as int
    // The sauna often leaves unchanged values out of its replies, so an already-off heater may never be reported again.
    if (n >= 3 && dpsMap().get("101") == false) { offConfirmed("still reported off after ${n} attempts"); return }
    rtSet("offAttempts", n + 1)
    runIn(n < 6 ? 6 : 30, "attemptOff")
    runIn(2, "queryStatus")
    if (n == 6) raise("FAILED TO CONFIRM HEATER OFF after repeated attempts. Still trying. Turn it off at the sauna panel.")
    rtSet("offSentAt", now())
    sendDps(["101": false])
}

private void offConfirmed(String how) {
    rtSet("pendingOff", false)
    state.remove("pendingOff")
    unschedule("attemptOff")
    log.info "heater OFF confirmed (${how})"
}

// =====================================================================================
//  Session limit and temperature caps (only runs while the heater is on)
// =====================================================================================
def sessionCheck() {
    if (restartIfWiped()) return
    def h = dpsMap().get("101")
    if (h == false) { clearHeaterClock(); return }                      // confirmed off
    if (h == null && !rtGet("heaterOnAt")) return                        // unknown and no clock: nothing to enforce yet
    runIn(20, "sessionCheck")                                            // first, so that an error below cannot stop the checks
    if (!rtGet("heaterOnAt")) setHeaterClock(now())
    long ms = now() - (rtGet("heaterOnAt") as long)
    if (ms < -60000L) {
        if (!rtGet("pendingOff")) turnOffHeater("the hub clock moved back, so the session length is unknown")
        return
    }
    long mins = Math.max(0L, ms).intdiv(60000)
    sendEvent(name: "sessionElapsedMinutes", value: mins)
    int limitMin = sessionLimit()
    int limitTemp = tempLimit()
    if (mins >= limitMin) {
        if (!rtGet("pendingOff")) turnOffHeater("session limit of ${limitMin} min reached")
    } else if (dpsMap().get("107") != null && (dpsMap().get("107") as int) > limitTemp) {
        if (!rtGet("pendingOff")) turnOffHeater("panel setpoint ${dpsMap().get('107')} above max ${limitTemp}")
    } else if (dpsMap().get("108") != null && (dpsMap().get("108") as int) > limitTemp) {
        if (!rtGet("pendingOff")) turnOffHeater("measured temperature ${dpsMap().get('108')} above max ${limitTemp}")
    }
}

// =====================================================================================
//  Connection management
// =====================================================================================
def connectDevice() {
    if (rtGet("stage") == "ready" || rtGet("stage") == "connecting" || rtGet("stage") == "negotiating") return
    if (!configured()) return
    rtSet("stage", "connecting")
    runIn(20, "negotiationTimeout")
    sendEvent(name: "healthStatus", value: "connecting")
    RXBUF.remove(mk("rx"))
    SESS.remove(mk("sk"))
    RT.put(mk("seq"), new java.util.concurrent.atomic.AtomicInteger(0))
    RT.put(mk("lastRx"), now())
    rtSet("rxFail", 0)
    try {
        interfaces.rawSocket.connect([byteInterface: true, readDelay: 150], ip, 6668)
    } catch (Throwable t) {
        log.warn "connect failed: ${t.message}"
        disconnect("connect failed")
        return
    }
    rtSet("stage", "negotiating")
    byte[] ln = randomBytes(16)
    SESS.put(mk("ln"), bytesToHex(ln))
    runIn(10, "negotiationTimeout")
    sendFrame(3, ln, localKey.getBytes("UTF-8"))
}

def negotiationTimeout() {
    if (rtGet("stage") == "negotiating" || rtGet("stage") == "connecting") disconnect("session negotiation timed out")
}

def disconnect(String why) {
    log.warn "disconnected: ${why}"
    unschedule("tick")
    unschedule("negotiationTimeout")
    rtSet("stage", "idle")
    closeSocketQuietly()
    SESS.remove(mk("sk"))
    if (device.currentValue("healthStatus") != "offline") sendEvent(name: "healthStatus", value: "offline")
    int n = (rtGet("retry") ?: 0) as int
    int delay = (n == 0) ? 2 : 10 * (1 << ((n - 1) > 5 ? 5 : (n - 1)))
    if (delay > 300) delay = 300
    if (delay > 15 && (rtGet("pendingOff") || rtGet("heaterOnAt"))) delay = 15     // heater may be on: get back quickly
    // a write that was in flight when the connection died may be replayed once after reconnect
    if (rtGet("lastWriteAt") && (now() - (rtGet("lastWriteAt") as long)) < 6000) rtSet("replayWrite", true)
    rtSet("retry", n + 1)
    log.info "reconnecting in ${delay}s"
    runIn(delay, "connectDevice")
}

private void closeSocketQuietly() {
    try { interfaces.rawSocket.close() } catch (Throwable t) { }
}

def socketStatus(String status) {
    dbg "socketStatus: ${status}"
    if (rtGet("stage") == null || rtGet("stage") == "idle") return
    if (status?.toLowerCase()?.contains("error") || status?.toLowerCase()?.contains("closed")) {
        disconnect("socket: ${status}")
    }
}

// Heater ON is refused while the hub is in one of the modes listed in the "blockedModes" preference. This only gates
// commands sent to the driver (app, voice assistants, automations). A start at the sauna's own panel is not affected.
private String blockedModeNow() {
    String cur = "${location.mode}"
    return blockedModeList().any { it.equalsIgnoreCase(cur) } ? cur : ""
}
private List blockedModeList() {
    return ("${blockedModes ?: ''}").split(",").collect { it.trim() }.findAll { it }
}

// Hubitat does not store an empty string as an attribute value, so "none" means starting is allowed.
private void updateBlockState() {
    String b = blockedModeNow() ?: "none"
    if ("${device.currentValue("startBlocked")}" != b) sendEvent(name: "startBlocked", value: b)
}

def tick() {
    if (restartIfWiped()) return
    updateBlockState()
    if (rtGet("stage") != "ready") return
    int poll = pollInterval()
    if (now() - lastRx() > poll * 3000L) {
        disconnect("no data from sauna for ${poll * 3}s")
        return
    }
    runIn(poll, "tick")          // first, so that an error below cannot stop the polling
    runIn(5, "replyCheck")
    RT.put(mk("tickAt"), now())
    sendHeartbeat()
    queryStatus()
}

// the sauna answers every heartbeat within a second; if it did not, the connection is dead
def replyCheck() {
    if (rtGet("stage") != "ready") return
    if (lastRx() < ((RT.get(mk("tickAt")) ?: 0) as long)) disconnect("no reply to heartbeat within 5s")
}

private void onReady() {
    unschedule("negotiationTimeout")
    rtSet("stage", "ready")
    rtSet("retry", 0)
    RT.put(mk("lastRx"), now())
    log.info "connected and authenticated (protocol 3.5)"
    sendEvent(name: "healthStatus", value: "online")
    runIn(pollInterval(), "tick")
    if (rtGet("pendingOff")) { rtSet("offAttempts", 0); runIn(1, "attemptOff") }   // only OFF may be resumed, never ON
    queryStatus()
    if (rtGet("replayWrite") && rtGet("lastWriteDps") && rtGet("lastWriteAt") && (now() - (rtGet("lastWriteAt") as long)) < 25000) {
        Map w = [:]
        rtGet("lastWriteDps").each { k, v -> w["${k}"] = v }
        log.info "replaying one write that was lost with the dropped connection: ${w}"
        rtSet("replayWrite", false)
        sendDps(w, false)
    }
    rtSet("replayWrite", false)
}

// =====================================================================================
//  Protocol: framing, send, receive
// =====================================================================================
private Object rtGet(String k) { return RT.get(mk(k)) }
private void rtSet(String k, Object v) {
    if (v == null) RT.remove(mk(k)) else RT.put(mk(k), v)
}
private Map dpsMap() {
    String k = mk("dps")
    RT.putIfAbsent(k, new java.util.concurrent.ConcurrentHashMap())
    return (Map) RT.get(k)
}
// Every key is a String. "${...}" alone is a GString, which a map treats as a different key from the same String.
private String mk(String k) { return "${device.id}:${k}" }
private void setHeaterClock(long t) { rtSet("heaterOnAt", t); state.heaterOnAt = t }   // state copy only for reboot survival
private void clearHeaterClock() { rtSet("heaterOnAt", null); state.remove("heaterOnAt") }

private long lastRx() { return ((RT.get(mk("lastRx")) ?: 0) as long) }

private int nextSeq() {
    String k = mk("seq")
    RT.putIfAbsent(k, new java.util.concurrent.atomic.AtomicInteger(0))
    return RT.get(k).incrementAndGet()
}

// A send that fails drops the connection and is not repeated here. Returns false if it failed.
private boolean sendFrame(int cmd, byte[] payload, byte[] key) {
    try {
        writeFrame(cmd, payload, key)
        return true
    } catch (Throwable t) {
        disconnect("send failed: ${t.message}")
        return false
    }
}

private void writeFrame(int cmd, byte[] payload, byte[] key) {
    int seq = nextSeq()
    byte[] iv = randomBytes(12)
    int len = payload.length + 12 + 16
    byte[] header = concat([[0x00, 0x00, 0x66, 0x99] as byte[], [0x00, 0x00] as byte[], u32(seq), u32(cmd), u32(len)])
    byte[] aad = slice(header, 4, 18)
    byte[] ct = gcmEncrypt(key, iv, aad, payload)
    byte[] frame = concat([header, iv, ct, [0x00, 0x00, 0x99, 0x66] as byte[]])
    interfaces.rawSocket.sendMessage(bytesToHex(frame))
}

private byte[] sessionKey() {
    String h = SESS.get(mk("sk"))
    return h ? hexToBytes(h) : null
}

private void sendSession(int cmd, byte[] payload) {
    byte[] sk = sessionKey()
    if (sk == null) { log.warn "no session key, not sending cmd ${cmd}"; return }
    sendFrame(cmd, payload, sk)
}

def queryStatus() {
    if (rtGet("stage") != "ready") return
    // protocol 3.5 DP_QUERY_NEW takes an empty JSON object (this is what TinyTuya sends)
    sendSession(16, "{}".getBytes("UTF-8"))
}

private void sendHeartbeat() {
    String q = groovy.json.JsonOutput.toJson([gwId: devId, devId: devId])
    sendSession(9, q.getBytes("UTF-8"))
}

// CONTROL_NEW (0x0d): "3.5" + 12 zero bytes + JSON {"protocol":5,"t":..,"data":{"dps":{...}}}
private void sendDps(Map dps, boolean remember = true) {
    // remember lights/setpoint writes so one can be replayed after a dropped connection.
    // Anything touching the heater power (DP 101) is never remembered or replayed.
    if (!remember || dps.containsKey("101")) { rtSet("lastWriteDps", null); rtSet("lastWriteAt", null) }
    else { rtSet("lastWriteDps", dps); rtSet("lastWriteAt", now()) }
    String json = groovy.json.JsonOutput.toJson([protocol: 5, t: now().intdiv(1000), data: [dps: dps]])
    byte[] hdr = concat(["3.5".getBytes("UTF-8"), new byte[12]])
    dbg "control: ${json}"
    sendSession(13, concat([hdr, json.getBytes("UTF-8")]))
}

def parse(String hex) {
    if (!connected()) return
    String key = mk("rx")
    String buf = (RXBUF.get(key) ?: "") + hex.toUpperCase()
    while (buf.length() >= 36) {
        // The length is not authenticated, so check it before use: nonce + tag at least, and real replies are far below 4 KB.
        long len = Long.parseLong(buf.substring(28, 36), 16)
        if (!buf.startsWith("00006699") || len < 28 || len > 4096) { protocolError("bad frame header"); return }
        int totalChars = (int) ((18 + len + 4) * 2)
        if (buf.length() < totalChars) break
        byte[] frame = hexToBytes(buf.substring(0, totalChars))
        buf = buf.substring(totalChars)
        RXBUF.put(key, buf)
        try { handleFrame(frame, (int) len) } catch (Throwable t) { protocolError("frame error: ${t.message}"); return }
        if (!connected()) { RXBUF.remove(key); return }
    }
    RXBUF.put(key, buf)
}
private boolean connected() { return rtGet("stage") == "ready" || rtGet("stage") == "negotiating" }
private void protocolError(String why) {
    RXBUF.remove(mk("rx"))
    disconnect("protocol error: ${why}")
}

private void handleFrame(byte[] frame, int len) {
    int cmd = ((frame[10] & 0xFF) << 24) | ((frame[11] & 0xFF) << 16) | ((frame[12] & 0xFF) << 8) | (frame[13] & 0xFF)
    byte[] aad = slice(frame, 4, 18)
    byte[] iv = slice(frame, 18, 30)
    byte[] ctTag = slice(frame, 30, 18 + len)
    RT.put(mk("lastRx"), now())

    if (rtGet("stage") == "negotiating") {
        if (cmd != 4) { dbg "ignoring cmd ${cmd} during negotiation"; return }
        byte[] realKey = localKey.getBytes("UTF-8")
        byte[] localNonce = hexToBytes(SESS.get(mk("ln")))
        byte[] pt
        try { pt = gcmDecrypt(realKey, iv, aad, ctTag) } catch (Throwable t) { disconnect("negotiation decrypt failed (wrong local key?)"); return }
        if (pt.length == 52) pt = slice(pt, 4, 52)
        if (pt.length < 48) { disconnect("negotiation reply too short"); return }
        byte[] remoteNonce = slice(pt, 0, 16)
        if (!sameBytes(hmacSha256(realKey, localNonce), slice(pt, 16, 48))) { disconnect("negotiation HMAC mismatch"); return }
        if (!sendFrame(5, hmacSha256(realKey, remoteNonce), realKey)) return
        byte[] x = new byte[16]
        for (int i = 0; i < 16; i++) x[i] = (byte) (localNonce[i] ^ remoteNonce[i])
        byte[] sk = slice(gcmEncrypt(realKey, slice(localNonce, 0, 12), null, x), 0, 16)
        SESS.put(mk("sk"), bytesToHex(sk))
        SESS.remove(mk("ln"))
        onReady()
        return
    }
    if (rtGet("stage") != "ready") return

    byte[] sk = sessionKey()
    byte[] pt
    try { pt = gcmDecrypt(sk, iv, aad, ctTag) } catch (Throwable t) {
        rtSet("rxFail", (rtGet("rxFail") ?: 0) + 1)
        log.warn "frame cmd ${cmd} failed to decrypt (${rtGet("rxFail")})"
        if (rtGet("rxFail") >= 3) disconnect("repeated decrypt failures")
        return
    }
    rtSet("rxFail", 0)
    if (pt.length == 0) return
    if (cmd == 13) return      // the type we send: a reply to it carries no status we rely on, and this ignores our own frames
    // find the JSON start (skips a return code and/or the "3.5"+12 zero byte header)
    int start = -1
    for (int i = 0; i < pt.length && i < 40; i++) { if (pt[i] == (byte) 0x7B) { start = i; break } }
    if (start < 0) { if (cmd != 9) dbg "cmd ${cmd}: no JSON payload (len ${pt.length})"; return }
    String txt = new String(slice(pt, start, pt.length), "UTF-8")
    dbg "cmd ${cmd}: ${txt}"
    try {
        def j = new groovy.json.JsonSlurper().parseText(txt)
        def dps = j?.dps ?: j?.data?.dps
        if (dps instanceof Map) applyDps(dps)
    } catch (Throwable t) { log.warn "could not parse cmd ${cmd} payload: ${t.message}" }
}

// =====================================================================================
//  Data points -> Hubitat attributes
// =====================================================================================
private void applyDps(Map dps) {
    Map cur = dpsMap()
    String u = "\u00B0" + (tempUnit ?: "F")
    dps.each { k, v ->
        if (v == null) return
        String key = "${k}"
        def prev = cur[key]
        boolean changed = (prev != v)
        cur[key] = v
        switch (key) {
            case "101":
                if (v == true) {
                    sendEvent(name: "switch", value: "on", descriptionText: "heater is on")
                    getChildDevice("${device.deviceNetworkId}-stop")?.sendEvent(name: "switch", value: "on")
                    if (!rtGet("heaterOnAt")) setHeaterClock(now())
                    if (changed) {
                        boolean mine = rtGet("lastOnCmdAt") && (now() - (rtGet("lastOnCmdAt") as long)) < 60000
                        log.warn "Heater is ON (${mine ? 'started from Hubitat' : 'started at the PANEL or elsewhere'})"
                        runIn(5, "sessionCheck")
                    }
                } else if (v == false) {
                    sendEvent(name: "switch", value: "off", descriptionText: "heater is off")
                    getChildDevice("${device.deviceNetworkId}-stop")?.sendEvent(name: "switch", value: "off")
                    clearHeaterClock()
                    // Count this as confirmation only if it can have come after our OFF, not from an older report.
                    if (rtGet("pendingOff") && rtGet("offSentAt") && (prev == true || now() - (rtGet("offSentAt") as long) >= 1000L)) offConfirmed("reported by the sauna")
                    unschedule("sessionCheck")
                    sendEvent(name: "sessionElapsedMinutes", value: 0)
                    if (changed) log.info "Heater is OFF"
                }
                break
            case "102": updateLight("bench", v, changed); break
            case "103": updateLight("overhead", v, changed); break
            case "110": updateLight("red", v, changed); break
            case "105": sendEvent(name: "sessionRemaining", value: v, unit: "min"); break
            case "107": sendEvent(name: "heatingSetpoint", value: v, unit: u); break
            case "108":
                sendEvent(name: "temperature", value: v, unit: u)
                getChildDevice("${device.deviceNetworkId}-temp")?.sendEvent(name: "temperature", value: v, unit: u)
                break
            case "111": sendEvent(name: "lightColor", value: "${v}"); break
            case "109": if (changed) log.info "DP 109 (unknown) changed: ${prev} -> ${v}"; break
            default: if (changed) log.info "unknown DP ${key}: ${prev} -> ${v}"
        }
    }
}

private void updateLight(String which, v, boolean changed) {
    def cd = getChildDevice("${device.deviceNetworkId}-${which}")
    if (cd) cd.sendEvent(name: "switch", value: (v == true ? "on" : "off"))
    if (changed) log.info "${which} light -> ${v == true ? 'on' : 'off'}"
}

// =====================================================================================
//  Child devices (lights)
// =====================================================================================
private void ensureChildren() {
    def kids = [bench: "Sauna Bench Light", overhead: "Sauna Overhead Light", red: "Sauna Red Light"]
    ensureTempChild()
    kids.each { k, label ->
        String dni = "${device.deviceNetworkId}-${k}"
        if (!getChildDevice(dni)) {
            try {
                addChildDevice("hubitat", "Generic Component Switch", dni, [name: label, label: label, isComponent: true])
                log.info "created child ${label}"
            } catch (Throwable t) { log.error "could not create child ${label}: ${t.message}" }
        }
    }
}

// Devices meant for voice assistants and other apps. Share THESE, never the parent: the parent carries the heater
// switch and the target temperature. Controlled by the "exposeAssistantDevices" preference (on by default).
private void ensureTempChild() {
    String dni = "${device.deviceNetworkId}-temp"
    String stopDni = "${device.deviceNetworkId}-stop"
    if (exposeAssistantDevices == false) {
        [dni, stopDni].each { d ->
            if (getChildDevice(d)) {
                try { deleteChildDevice(d); log.info "removed assistant device ${d}" } catch (Throwable t) { log.error "could not remove ${d}: ${t.message}" }
            }
        }
        return
    }
    def cd = getChildDevice(dni)
    if (!cd) {
        try {
            cd = addChildDevice("hubitat", "Generic Component Temperature Sensor", dni,
                                [name: "Sauna Temperature", label: "Sauna Temperature", isComponent: true])
            log.info "created child Sauna Temperature"
        } catch (Throwable t) { log.error "could not create child Sauna Temperature: ${t.message}"; cd = null }
    }
    def cur = device.currentValue("temperature")
    if (cd && cur != null) cd.sendEvent(name: "temperature", value: cur, unit: (device.currentState("temperature")?.unit ?: "\u00B0F"))
    if (!getChildDevice(stopDni)) {
        try {
            def sd = addChildDevice("hubitat", "Generic Component Switch", stopDni,
                                    [name: "Sauna Heater", label: "Sauna Heater", isComponent: true])
            sd.sendEvent(name: "switch", value: "off")
            log.info "created child Sauna Heater (off-only)"
        } catch (Throwable t) { log.error "could not create child Sauna Heater: ${t.message}" }
    }
    mirrorHeaterChild()
}

private String childDp(cd) {
    String dni = cd?.deviceNetworkId ?: ""
    if (dni.endsWith("-bench")) return "102"
    if (dni.endsWith("-overhead")) return "103"
    if (dni.endsWith("-red")) return "110"
    return null
}

// =====================================================================================
//  Helpers
// =====================================================================================
private void raise(String msg) {
    log.error msg
    sendEvent(name: "alert", value: msg, isStateChange: true)
}

private void dbg(String msg) { if (logEnable) log.debug msg }

