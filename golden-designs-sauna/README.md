# Golden Designs Sauna for Hubitat

Local control of a Golden Designs sauna's heater and lights over the Tuya 3.5 protocol. No cloud is needed once you have the local key.

> **Warning: this driver can switch on a sauna heater.**
> Use it at your own risk. It is not affiliated with or endorsed by Golden Designs or Tuya. It is no substitute for the sauna's own timer and high-limit cutoff. Do not start the heater unless someone has checked that the sauna is clear.

## Tested with
- One sauna, controller board `JCKZ-01-C-30`, paired with the Smart Life app
- Hubitat C-8, firmware 2.5.3.149
- **Fahrenheit.** Celsius has a 65 °C ceiling but has not been tested on a sauna. You must choose the unit the sauna shows before the driver will start the heater. If you choose the wrong one, the ceiling will be wrong.

Other models may use different data points. See [datapoints.md](datapoints.md).

## What it does
- Heater off, start, target temperature, current temperature, panel timer
- Bench, overhead and red lights, and the overhead light color
- An off-only "Sauna Heater" switch and a temperature sensor for voice assistants

## Safety behavior
- Starting the heater requires the **Allow heater ON commands** preference, which is off by default.
- The standard Switch `on` command **does nothing**. Only `startHeater` or the sauna's panel starts the heater, so a dashboard, assistant or rule cannot start it by accident.
- A start is sent once and never retried or replayed. Off is repeated until the sauna confirms it, including after an outage, hub reboot or driver update.
- The driver turns the heater off at the session limit (default 60 minutes) or above the maximum temperature (150 °F or 65 °C). Preferences can lower these limits but not raise them.
- Optional: refuse starts while the hub is in chosen modes (for example `Vacation`). Starts at the panel are not affected.
- The driver can only act while it is connected to the sauna. Keep the panel timer as your backstop.

## Install
With Hubitat Package Manager, use **Install → From a URL** with this package's `packageManifest.json`. Or in **Drivers Code → New Driver**, import `SaunaDriver.groovy`.

Then **Devices → Add Device → Virtual**, type **Golden Designs Sauna (Tuya 3.5)**, and set:
- The sauna's IP address (give it a DHCP reservation)
- The Tuya device ID and local key
- The temperature unit the sauna shows
- Leave **Allow heater ON commands** off until you have checked that temperature and lights work.

`healthStatus` should become `online`. The sauna may accept only one local connection, so close Smart Life while testing.

### Already installed it by hand?
Installing through Package Manager may add a **second** driver with the same name, leaving your device on the old one. Updates would then never reach it. With the heater off:
1. Open the sauna's device page. In the **Type** list, pick the other "Golden Designs Sauna (Tuya 3.5)" entry, then **Save Device**.
2. Check your preferences, then **Save Preferences**.
3. Check that `healthStatus` is `online`.
4. Under **Drivers Code**, delete the old entry, the one no device uses.

## Getting the device ID and local key
Tuya does not show the local key in the Smart Life app or on the device. You fetch it once through a free Tuya developer account.

1. Pair the sauna in the Smart Life app.
2. At [iot.tuya.com](https://iot.tuya.com), sign up and go to **Cloud → Development → Create Cloud Project**. Choose the data center for your Smart Life account's region.
3. Make sure the project has the **IoT Core** API service (under **Service API**). The free trial can expire and need renewing.
4. In the project, open **Devices → Link App Account → Add App Account**. Scan the QR code from the Smart Life app (**Me**, then the scan icon). The sauna should now be listed.
5. On the project's **Overview** tab, copy the **Access ID** and **Access Secret**.
6. On a computer, run:
   ```
   python3 -m pip install tinytuya
   python3 -m tinytuya wizard
   ```
   Enter the Access ID, Access Secret and your region when asked.
7. The wizard saves `devices.json` in the folder you ran it from. Find the sauna's entry:
   - `"id"` is the **Tuya device ID**
   - `"key"` is the **Tuya local key**
8. Enter both in the driver preferences. Get the IP address from your router.

The local key **changes whenever the sauna is paired again**, for example after a Wi-Fi reset. Run the wizard again and update the preference.

`devices.json`, `tinytuya.json`, `tuya-raw.json` and `snapshot.json` can contain secrets. Never post or commit them.

## Sharing with voice assistants
Share only **Sauna Temperature**, **Sauna Heater** and the lights. Do not share the main sauna device. "Turn off the sauna heater" works; turning it on is ignored.

## Recommended Rule Machine backup
- Trigger on the sauna switch changing. If on: wait 1:02:00 (cancelable), turn it off, and repeat a few times. If off: stop the repeats and cancel the delay.
- A second rule: when `sessionElapsedMinutes` is over 65 and the sauna is on, turn it off.

These also run through your hub, so they do not help if the hub cannot reach the sauna.
