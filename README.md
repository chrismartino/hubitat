# hubitat

Hubitat Elevation drivers and apps by chrismartino.

| Package | What it does |
|---|---|
| [Golden Designs Sauna](golden-designs-sauna/) | Local control of a Golden Designs sauna (Tuya 3.5): heater, temperature, timer and lights |

Licensed under [Apache 2.0](LICENSE). Use at your own risk.

## How this was built
The code and documentation here were written largely with an AI assistant (Claude), directed by me and tried on my own equipment. That includes the hand-written AES-GCM encryption in the sauna driver. It has not had an independent code or security review. Each package's README says what it was tested with. Read the code before you rely on it.

## Contributing
Issues and pull requests are welcome, including AI-assisted ones. Please:
- Say if AI wrote a meaningful part of the change.
- Say what you tested, on which hardware and firmware. "Not tested on a device" is fine, but say so.
- Understand what you're submitting and be able to explain it.
- Don't weaken a safety limit.
- Remove keys, tokens, device IDs and IP addresses from code and logs.

Contributions are accepted under the Apache 2.0 license.

Pull requests are checked automatically. To run the same checks first: `python3 ci/check_packages.py` and `ci/groovy-tests.sh` (needs Docker).

Maintainer release steps are in [RELEASING.md](RELEASING.md).
