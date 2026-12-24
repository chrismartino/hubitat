// Runs the unmodified driver against a simulated hub (clock, scheduler, saved state) and a simulated sauna that
// speaks protocol 3.5 using Java's own AES-GCM. Run with ci/groovy-tests.sh
import org.codehaus.groovy.control.CompilerConfiguration
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.xml.bind.DatatypeConverter as DC

abstract class HubStub extends Script {
    def metadata(Closure c) { }
    def now() { binding.w.now }
    def sendEvent(Map m) { binding.w.attrs[m.name] = m.value; if (m.name == "alert") binding.w.alerts << "${m.value}".toString() }
    def runIn(n, String job) { assert n >= 0; binding.w.jobs[job] = binding.w.now + n * 1000L }
    def runEvery1Minute(String job) { binding.w.everyMinute << job }
    def unschedule() { binding.w.jobs.clear(); binding.w.everyMinute.clear() }
    def unschedule(String job) { binding.w.jobs.remove(job) }
    def getChildDevice(String dni) { null }
}

class Sim {
    static final byte[] KEY = (1..16) as byte[]      // dummy key
    static final Map HEX = [hexStringToByteArray: { String h -> DC.parseHexBinary(h) }, byteArrayToHexString: { byte[] b -> DC.printHexBinary(b) }]
    // hub
    long now = 1000000000000L
    Map prefs, state = [:], attrs = [:], jobs = [:]
    Set everyMinute = []
    List alerts = [], errors = []
    String mode = "Day", id = UUID.randomUUID()
    def driver
    // sauna
    boolean up = true, sendThrows = false, ignoreOff = false, reportHeater = true
    Map dps = ["101": false, "107": 140, "108": 100]
    List received = [], replies = []
    byte[] sessionKey

    Sim(Map p = [:]) {
        prefs = [allowHeaterOn: true, maxTemp: null, maxSessionMinutes: null, tempUnit: "F", blockedModes: "Vacation", logEnable: false,
                 pollSeconds: 15, ip: "sauna", devId: "test", localKey: new String(KEY), protocolVersion: "3.5", exposeAssistantDevices: false] + p
        loadDriver()
    }
    // Loading again gives new, empty static fields and leaves schedules and saved state alone: a driver update.
    void loadDriver() {
        def b = new Binding(prefs + [w: this, state: state])
        b.setVariable("log", [info: { }, warn: { }, error: { }, debug: { }])
        b.setVariable("location", [mode: mode, modes: [[name: "Day"], [name: "Vacation"]]])
        b.setVariable("device", [id: id, deviceNetworkId: "test", currentValue: { String n -> attrs[n] }, currentState: { String n -> null }])
        b.setVariable("hubitat", [helper: [HexUtils: HEX]])
        b.setVariable("interfaces", [rawSocket: [close: { -> }, sendMessage: { String f -> receive(f) },
                                                 connect: { Map o, String ip, int port -> if (!up) throw new IOException("unreachable") }]])
        driver = new GroovyShell(getClass().classLoader, b, new CompilerConfiguration(scriptBaseClass: HubStub.name))
            .parse(new File("golden-designs-sauna/SaunaDriver.groovy"))
    }
    Sim start() { driver.initialize(); run(10); assert stage() == "ready"; this }
    Sim heaterOnAtPanel() { dps["101"] = true; run(20); this }
    String stage() { driver.rtGet("stage") }
    List heaterWrites() { received.findAll { it.containsKey("101") }.collect { it["101"] } }

    void run(long seconds) {
        seconds.times {
            now += 1000L
            def due = jobs.findAll { k, t -> t <= now }.keySet() as List
            due.each { jobs.remove(it) }
            if (now.intdiv(1000) % 60 == 0) due.addAll(everyMinute)
            due.each { job -> guarded { driver."$job"() } }
            while (replies) { def r = replies.remove(0); guarded { driver.parse(r) } }
        }
    }
    // Hubitat logs an exception from a job and carries on
    void guarded(Closure c) { try { c() } catch (Throwable t) { errors << t } }

    static byte[] gcm(int mode, byte[] key, byte[] iv, byte[] aad, byte[] data) {
        def c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv))
        if (aad) c.updateAAD(aad)
        c.doFinal(data)
    }
    static byte[] hmac(byte[] data) { def m = Mac.getInstance("HmacSHA256"); m.init(new SecretKeySpec(KEY, "HmacSHA256")); m.doFinal(data) }
    static String frame(int cmd, byte[] key, byte[] plain) {
        byte[] iv = new byte[12]; new Random().nextBytes(iv)
        String head = String.format("0000%08X%08X%08X", 1, cmd, plain.length + 28)
        "00006699" + head + DC.printHexBinary(iv) + DC.printHexBinary(gcm(1, key, iv, DC.parseHexBinary(head), plain)) + "00009966"
    }
    void receive(String hex) {
        if (sendThrows) throw new IOException("Broken pipe")
        if (!up) return
        byte[] f = DC.parseHexBinary(hex)
        int cmd = java.nio.ByteBuffer.wrap(f, 10, 4).getInt()
        byte[] key = (cmd in [3, 5]) ? KEY : sessionKey
        byte[] plain = gcm(2, key, f[18..29] as byte[], f[4..17] as byte[], f[30..(f.length - 5)] as byte[])
        if (cmd == 3) {
            byte[] nonce = new byte[16]; new Random().nextBytes(nonce)
            replies << frame(4, KEY, ((nonce as List) + (hmac(plain) as List)) as byte[])
            byte[] x = (0..15).collect { (byte) (plain[it] ^ nonce[it]) } as byte[]
            sessionKey = gcm(1, KEY, plain[0..11] as byte[], null, x)[0..15] as byte[]
        } else if (cmd == 9) {
            replies << frame(9, sessionKey, new byte[0])
        } else if (cmd == 16) {
            replies << status(reportHeater ? dps : dps.findAll { it.key != "101" })
        } else if (cmd == 13) {
            Map w = new groovy.json.JsonSlurper().parseText(new String(plain[15..-1] as byte[], "UTF-8")).data.dps
            received << w
            if (!(ignoreOff && w["101"] == false)) dps.putAll(w)
        }
    }
    String status(Map values) { frame(16, sessionKey, groovy.json.JsonOutput.toJson([dps: values]).getBytes("UTF-8")) }
}

int failed = 0
def test = { String name, Closure body ->
    try { body(); println "  ok   ${name}" }
    catch (Throwable t) { failed++; println "  FAIL ${name}: ${t.message}" }
}

// ---------- starting ----------
test("standard on() and the Sauna Heater child never start the heater") {
    def s = new Sim().start(); s.driver.on(); s.driver.componentOn([deviceNetworkId: "test-stop"]); s.run(60); assert s.received == []
}
test("startHeater sends the start exactly once") {
    def s = new Sim().start(); s.driver.startHeater(); s.run(120); assert s.heaterWrites() == [true]
}
test("a start is never repeated after a dropped connection") {
    def s = new Sim().start(); s.up = false; s.driver.startHeater(); s.driver.disconnect("test"); s.up = true; s.run(300)
    assert s.stage() == "ready" && s.received == []
}
test("startHeater is refused without the preference, without a unit, or when not connected") {
    [new Sim(allowHeaterOn: false).start(), new Sim(tempUnit: null).start(), new Sim()].each { it.driver.startHeater(); assert it.received == [] }
}
test("startHeater is refused in a blocked mode") {
    def s = new Sim(); s.mode = "Vacation"; s.loadDriver(); s.start(); s.driver.startHeater(); assert s.received == []
}
test("startHeater is refused when the setpoint is unknown, or setpoint or temperature is above the ceiling") {
    [[["107": 151], "F"], [["107": null], "F"], [["107": 66], "C"], [["108": 151], "F"]].each { d, unit ->
        def s = new Sim(tempUnit: unit, maxTemp: 200); s.dps = ["101": false, "107": 60, "108": 50] + d
        s.start(); s.driver.startHeater(); assert s.heaterWrites().findAll { it } == []
    }
}
test("startHeater is refused while an OFF is unconfirmed") {
    def s = new Sim().start().heaterOnAtPanel(); s.ignoreOff = true; s.driver.off(); s.driver.startHeater(); assert !s.heaterWrites().contains(true)
}

// ---------- limits ----------
test("ceilings are 150 F / 65 C and 60 minutes; preferences only lower them, including 0") {
    [[null, "F", 150], [200, "F", 150], [120, "F", 120], [0, "F", 0], [null, "C", 65], [150, "C", 65]].each { max, unit, want ->
        assert new Sim(maxTemp: max, tempUnit: unit).driver.tempLimit() == want
    }
    [[null, 60], [90, 60], [10, 10], [0, 0]].each { max, want -> assert new Sim(maxSessionMinutes: max).driver.sessionLimit() == want }
}
test("the panel timer cannot run past the session limit") {
    def s = new Sim().start().heaterOnAtPanel(); s.run(30 * 60); s.driver.setSessionTimer(60)
    assert s.received.last()["105"] in [29, 30]
    s.run(26 * 60); int n = s.received.size(); s.driver.setSessionTimer(5); assert s.received.size() == n
}
test("setpoints above the ceiling are refused") {
    def s = new Sim().start(); s.driver.setHeatingSetpoint(151); assert s.received == []; s.driver.setHeatingSetpoint(150); assert s.received == [["107": 150]]
}

// ---------- cutoff ----------
def cutOffBy = { Sim s, long startedAt, int minutes ->
    while (s.dps["101"] && s.now - startedAt < 4 * 3600000L) s.run(1)
    long took = (s.now - startedAt).intdiv(1000)
    assert !s.dps["101"] && took <= minutes * 60 : "heater was on for ${took}s"
}
test("a panel start is cut off at 60 minutes, not before") {
    def s = new Sim().start(); long t = s.now; s.heaterOnAtPanel(); s.run(58 * 60); assert s.dps["101"]; cutOffBy(s, t, 62)
}
test("over-temperature turns the heater off") {
    def s = new Sim().start().heaterOnAtPanel(); s.dps["108"] = 151; s.run(60); assert !s.dps["101"]
}
test("the cutoff survives a driver update that wipes memory") {
    def s = new Sim().start(); long t = s.now; s.heaterOnAtPanel(); s.run(30 * 60); s.loadDriver(); cutOffBy(s, t, 62); assert s.stage() == "ready"
}
test("the cutoff survives a hub reboot") {
    def s = new Sim().start(); long t = s.now; s.heaterOnAtPanel(); s.run(30 * 60); s.jobs.clear(); s.loadDriver(); s.driver.initialize(); cutOffBy(s, t, 62)
}
test("the cutoff survives send errors") {
    def s = new Sim().start(); long t = s.now; s.heaterOnAtPanel(); s.run(300); s.sendThrows = true; s.run(40); s.sendThrows = false; cutOffBy(s, t, 62)
}
test("a cutoff during an outage is sent soon after the network returns") {
    def s = new Sim().start().heaterOnAtPanel(); s.run(30 * 60); s.up = false; s.run(60 * 60); s.up = true; s.run(45); assert !s.dps["101"]
}

// ---------- OFF ----------
test("off works even when starting is not allowed") {
    def s = new Sim(allowHeaterOn: false).start().heaterOnAtPanel(); s.driver.off(); s.run(60); assert s.heaterWrites() == [false] && !s.driver.rtGet("pendingOff")
}
test("an OFF given during a 10 minute outage is delivered afterwards, and the user is warned") {
    def s = new Sim().start().heaterOnAtPanel(); s.up = false; s.run(60); s.driver.off(); s.run(600)
    assert s.alerts.count { it.startsWith("HEATER OFF NOT SENT YET") } == 1
    s.up = true; s.run(45); assert !s.dps["101"]
}
test("a pending OFF survives a driver update") {
    def s = new Sim().start().heaterOnAtPanel(); s.up = false; s.driver.off(); s.run(30); s.loadDriver(); s.up = true; s.run(120); assert !s.dps["101"]
}
test("off() right after a driver update works") {
    def s = new Sim().start().heaterOnAtPanel(); s.loadDriver(); s.driver.off(); s.run(30); assert !s.dps["101"]
}
test("an ignored OFF is repeated until it works, with one alert") {
    def s = new Sim().start().heaterOnAtPanel(); s.ignoreOff = true; s.driver.off(); s.run(300)
    assert s.alerts.count { it.startsWith("FAILED TO CONFIRM") } == 1
    s.ignoreOff = false; s.run(45); assert !s.dps["101"] && !s.driver.rtGet("pendingOff")
}
test("a lost OFF is not confirmed from an old cached value") {
    def s = new Sim().start(); s.dps["101"] = true; s.ignoreOff = true; s.driver.off(); s.run(8)
    assert s.driver.rtGet("pendingOff"); s.ignoreOff = false; s.run(30); assert !s.dps["101"]
}
test("OFF finishes when the heater was already off and the sauna does not report it again") {
    def s = new Sim().start(); s.reportHeater = false; s.driver.off(); s.run(60); assert !s.driver.rtGet("pendingOff") && s.alerts == []
}

// ---------- connection ----------
test("a leftover partial frame does not break the next connection") {
    def s = new Sim().start(); s.driver.parse(s.status(s.dps).substring(0, 80)); s.driver.disconnect("test"); s.run(10); assert s.stage() == "ready"
}
test("bad frame lengths and garbage drop the connection, which then recovers") {
    ["FFFFFFFF", "7FFFFFFF", "00000000", "0000000A", "00100000"].collect { "00006699" + "0" * 20 + it }.plus("AB" * 40).each { bad ->
        def s = new Sim().start(); s.driver.parse(bad); assert s.stage() == "idle"; s.run(20); assert s.stage() == "ready"
    }
}
test("a send error during the handshake recovers") {
    def s = new Sim(); s.sendThrows = true; s.driver.initialize(); s.run(5); s.sendThrows = false; s.run(60); assert s.stage() == "ready"
}
test("a local key of the wrong length is refused without connecting") {
    def s = new Sim(localKey: "short"); s.driver.initialize(); s.run(120); assert s.stage() == "idle" && s.attrs.healthStatus == "offline" && !s.errors
}
test("any poll setting keeps polling") {
    [-5, 0, 100000].each { def s = new Sim(pollSeconds: it).start(); s.dps["108"] = 123; s.run(61); assert s.attrs.temperature == 123 }
}
test("our own OFF frame reflected back is not taken as status") {
    def s = new Sim().start().heaterOnAtPanel()
    s.driver.parse(Sim.frame(13, s.sessionKey, ("3.5" + "\0" * 12 + '{"data":{"dps":{"101":false}}}').getBytes("UTF-8")))
    assert s.driver.dpsMap()["101"] == true
}
test("a frame with a bad authentication tag is ignored") {
    def s = new Sim().start().heaterOnAtPanel(); String f = s.status(["101": false])
    int i = f.length() - 10; s.driver.parse(f.substring(0, i) + (f[i] == "0" ? "1" : "0") + f.substring(i + 1))
    assert s.driver.dpsMap()["101"] == true
}
test("a lost light or setpoint write is replayed at most once") {
    def s = new Sim().start(); s.driver.setHeatingSetpoint(120); 4.times { s.driver.disconnect("flap"); s.run(5) }
    assert s.received.count { it.containsKey("107") } == 2
}
test("AES-GCM matches Java's for random input") {
    def d = new Sim().driver, r = new Random(1)
    200.times {
        byte[] k = new byte[16], iv = new byte[12], aad = new byte[1 + r.nextInt(40)], p = new byte[r.nextInt(300)]
        [k, iv, aad, p].each { b -> r.nextBytes(b) }
        assert d.gcmEncrypt(k, iv, aad, p) == Sim.gcm(1, k, iv, aad, p) && d.gcmDecrypt(k, iv, aad, Sim.gcm(1, k, iv, aad, p)) == p
    }
}

if (failed) { println "${failed} test(s) failed"; System.exit(1) }
println "safety tests: ok"
