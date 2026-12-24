# Changelog

## 1.0.1 (2026-12-24)
Safety fixes. Update with the heater off, then check that `healthStatus` returns to `online` within about two minutes.

**Behavior changes**
- Starting the heater or setting a temperature requires a temperature unit in preferences. It no longer defaults to Fahrenheit.
- Starting is refused while a heater OFF is unconfirmed, or if the measured temperature is above the maximum.
- `setSessionTimer` is shortened to the time left in the session.
- A maximum temperature or session length of 0 now means 0. It used to count as blank.
- Polling is limited to 10 to 60 seconds.

**Fixed**
- A driver update could stop polling, the session cutoff and heater OFF until the driver was initialized again.
- Heater OFF was dropped after about a minute without a connection. It is now kept until confirmed, including across reboots and updates.
- An error while sending could permanently stop polling, the session cutoff or OFF retries.
- Leftover or malformed data could prevent reconnecting.
- Heater OFF could be reported as confirmed from an old status.
- Reconnecting is faster while the heater may be on.
- A local key of the wrong length now gives a clear error, and blocked mode names that do not exist raise an alert.

## 1.0.0 (2026-12-22)
First public release. Temperature is capped at 150 °F / 65 °C and sessions at 60 minutes.
