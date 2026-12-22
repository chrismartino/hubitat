// Loads the sauna driver with a stand-in for Hubitat and checks the heater safety rules. Run with ci/groovy-tests.sh
import org.codehaus.groovy.control.CompilerConfiguration

abstract class HubStub extends Script {
    def metadata(Closure c) { }
    def now() { System.currentTimeMillis() }
    def sendEvent(Map m) { binding.events << m }
    def runIn(Object... a) { }
    def runEvery1Minute(Object... a) { }
    def unschedule(Object... a) { }
    def getChildDevice(String dni) { null }
}

def load = { Map prefs = [:], String mode = "Day", Map dps = ["107": 140, "101": false], String stage = "ready" ->
    def b = new Binding()
    def defaults = [allowHeaterOn: true, maxTemp: null, maxSessionMinutes: null, tempUnit: "F", blockedModes: "Vacation",
                    logEnable: false, pollSeconds: 15]
    (defaults + prefs).each { k, v -> b.setVariable(k, v) }
    def quiet = [info: { }, warn: { }, error: { }, debug: { }]
    b.setVariable("log", quiet)
    b.setVariable("events", [])
    b.setVariable("state", [:])
    b.setVariable("location", [mode: mode])
    b.setVariable("device", [id: UUID.randomUUID().toString(), deviceNetworkId: "test", currentValue: { String n -> null }])
    def cfg = new CompilerConfiguration(scriptBaseClass: HubStub.name)
    def driver = new GroovyShell(this.class.classLoader, b, cfg).parse(new File("golden-designs-sauna/SaunaDriver.groovy"))
    // Capture what really goes to the socket, then decrypt it: nothing inside the driver is replaced.
    def sent = []
    def key = new byte[16]      // dummy all-zero session key
    def id = b.getVariable("device").id
    def hex = [hexStringToByteArray: { String h -> javax.xml.bind.DatatypeConverter.parseHexBinary(h) },
               byteArrayToHexString: { byte[] x -> javax.xml.bind.DatatypeConverter.printHexBinary(x) }]
    b.setVariable("hubitat", [helper: [HexUtils: hex]])
    b.setVariable("interfaces", [rawSocket: [sendMessage: { String frame ->
        byte[] f = hex.hexStringToByteArray(frame)
        byte[] plain = driver.gcmDecrypt(key, f[18..29] as byte[], f[4..17] as byte[], f[30..(f.length - 5)] as byte[])
        def msg = new groovy.json.JsonSlurper().parseText(new String(plain[15..(plain.length - 1)] as byte[], "UTF-8"))
        sent << msg.data.dps
    }]])
    driver.SESS.put("${id}:sk", hex.byteArrayToHexString(key))
    driver.RT.put("${id}:seq", new java.util.concurrent.atomic.AtomicInteger(0))
    driver.rtSet("stage", stage)
    driver.dpsMap().putAll(dps)
    [driver: driver, sent: sent]
}

int failed = 0
def test = { String name, Closure body ->
    try { body(); println "  ok   ${name}" }
    catch (Throwable t) { failed++; println "  FAIL ${name}: ${t.message}" }
}

test("standard on() never sends anything") {
    def s = load(); s.driver.on(); assert s.sent == []
}
test("startHeater sends the start exactly once when everything allows it") {
    def s = load(); s.driver.startHeater(); assert s.sent == [["101": true]]
}
test("startHeater is refused without the preference, in a blocked mode, or when not connected") {
    [load([allowHeaterOn: false]), load([:], "Vacation"), load([:], "Day", ["107": 140], "idle")].each {
        it.driver.startHeater(); assert it.sent == []
    }
}
test("startHeater is refused when the setpoint is unknown or above the ceiling") {
    [load([maxTemp: 200], "Day", ["107": 151]), load([:], "Day", [:]), load([tempUnit: "C", maxTemp: 150], "Day", ["107": 66])].each {
        it.driver.startHeater(); assert it.sent == []
    }
}
test("temperature ceiling: 150 F / 65 C, preferences can only lower it") {
    assert load().driver.tempLimit() == 150
    assert load([maxTemp: 200]).driver.tempLimit() == 150
    assert load([maxTemp: 120]).driver.tempLimit() == 120
    assert load([tempUnit: "C"]).driver.tempLimit() == 65
    assert load([tempUnit: "C", maxTemp: 150]).driver.tempLimit() == 65
}
test("session ceiling: 60 minutes, preferences can only lower it") {
    assert load().driver.sessionLimit() == 60
    assert load([maxSessionMinutes: 90]).driver.sessionLimit() == 60
    assert load([maxSessionMinutes: 10]).driver.sessionLimit() == 10
}
test("off works even when starting is not allowed") {
    def s = load([allowHeaterOn: false], "Vacation", ["101": true]); s.driver.off(); assert s.sent == [["101": false]]
}
test("the Sauna Heater child cannot start the heater") {
    def s = load(); s.driver.componentOn([deviceNetworkId: "test-stop"]); assert s.sent == []
}

if (failed) { println "${failed} test(s) failed"; System.exit(1) }
println "safety tests: ok"
