# Releasing

Hubitat Package Manager reads the manifests on `main`, so **merging to `main` publishes the release**. Test before you merge.

1. Branch `dev` from a fresh `main` and make the change.
2. Test it on a hub. If it affects the heater, test it in person at the sauna.
3. Update the version in all of these:

   | File | What to change |
   |---|---|
   | `<package>/packageManifest.json` | `version`, `dateReleased`, `releaseNotes` |
   | The driver | the `Version x.y.z` header line |
   | `<package>/CHANGELOG.md` | a `## x.y.z` entry |

4. Open a pull request. The checks must pass.
5. Merge. The Release workflow tags `<package>-vx.y.z` and creates a GitHub release from the changelog entry.
6. On your hub, run Update in Package Manager and confirm the device reconnects.

## Version numbers
- `1.0.1`: a fix
- `1.1.0`: a new feature
- `2.0.0`: users have to change something, such as a command their rules use

## Cautions
- Package Manager can install updates automatically. Put any behavior change first in `releaseNotes`.
- To roll back, publish the old code under a higher version. A lower version is not offered as an update.
