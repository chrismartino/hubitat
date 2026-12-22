# Data points

Only data points observed on a real device (controller JCKZ-01-C-30) are listed.

| DP | Meaning | Type | Observed values | Evidence |
|----|---------|------|-----------------|----------|
| 101 | Heater power | bool | false = off, true = on | false->true at the moment power was pressed on at the panel; false again after it was switched off |
| 102 | Bench light on/off | bool | | toggled together with 103 by the main light button; toggled alone by the left up arrow in separate-lights mode (bench went off, DP 102 False) |
| 103 | Overhead (multicolor) light on/off | bool | | toggled alone by the right down arrow in separate-lights mode (overhead off, DP 103 False) |
| 105 | Session timer, minutes remaining | int | 60 at power-on (panel max 60), 59, 58, 57 as set; 13 and 55 seen with heater off | followed panel timer exactly; idle (heater off) value is retained from earlier, meaning not understood |
| 107 | Target temperature | int | 130, 129, 128 | followed panel setpoint; unit presumed F (panel read 70 at power-on, matching DP 108), min/max not yet tested |
| 108 | Current temperature | int | 68 to 79 | rose after heater on; flickers +-1 |
| 109 | ? (unconfirmed idea: pairing/connected flag) | bool | always true | never changed during any test; testing the idea would need re-pairing or taking the device offline, so not done. Driver ignores it but logs changes. |
| 110 | Red light on/off | bool | | toggled by the middle light button; no other DP moved |
| 111 | Light color (name) | string | Red, Orange, Pink, Scroll, White, Purple, Blue, Cyan, Green, Yellow (then Red) | cycled by press-and-hold of the light button; Red is the default when lights turn on. Names are the device's own strings; "Scroll" probably a color-cycling mode (not confirmed). Writing 111 works (confirmed live: every color name changed the overhead light). The overhead must be on. |

## Behavior notes
- The device often reports only a few DPs per status reply. Merge replies; do not treat a missing DP as a change.
- Panel changes can take up to about a minute to appear in the status stream.
- Target temperature and timer cannot be changed at the panel while the heater is off, so their lower/upper limits are untested (only seen: 107 = 128..130, 105 = 57..60).
- Lights: while the red light (DP 110) is on, the overhead light (DP 103) could not be switched from Hubitat ( appears to be a hardware interlock. Confirm at the panel before relying on it).
- Light writes (DP 102, 103, 110 as bool) work from Hubitat via CONTROL_NEW 0x0d; the sauna confirms with a status report within seconds.
- Single local connection: close Smart Life while testing.
- "Separate lights" mode (hold light button until the panel shows "2n") lives only on the panel and has no DP.

