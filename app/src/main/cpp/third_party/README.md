# Third-party sources

Header-only code built into `libkollatz_link.so` (see `../CMakeLists.txt`). Nothing else in
the app uses it.

| Folder | What | Upstream | Revision | Licence |
|---|---|---|---|---|
| `link/` | Ableton Link, `include/` only, its tests left out | https://github.com/Ableton/link | `a8486ac` (2026-12-07) | GPL-2.0-or-later, or a proprietary licence from Ableton: `link/LICENSE.md` |
| `asio/` | Asio standalone, `include/` only | https://github.com/chriskohlhoff/asio, as Link's `modules/asio-standalone` submodule pins it | `8806a68`, Asio 1.38.2 | Boost Software License 1.0: `asio/LICENSE_1_0.txt` |

## How Kollatz ships Link

Link is GPL unless Ableton grants a proprietary licence. Kollatz is released under the GNU GPL,
version 3 or later (`LICENSE` at the root), with the source of every release published, which
is how it ships Link without that licence. Ableton's guidelines are followed all the same
(`Ableton Link Guidelines.pdf` in the upstream repository: the name written "Ableton Link" in
full, its state shown as enabled or disabled). See `docs/link.md`.

## Updating

```sh
git clone https://github.com/Ableton/link.git && cd link
git submodule update --init modules/asio-standalone
# then, from this folder:
rm -rf link/include asio/include
cp -r <clone>/include link/ && rm -rf link/include/ableton/test
cp <clone>/LICENSE.md <clone>/GNU-GPL-v2.0.md link/
cp -r <clone>/modules/asio-standalone/include asio/    # the real folder: asio/include is a symlink to it
cp <clone>/modules/asio-standalone/{LICENSE_1_0.txt,COPYING} asio/
find asio/include -name 'Makefile*' -delete
```

If the Asio version changed, change `ASIO_VERSION_NAMESPACE` in `../CMakeLists.txt` to match
`asio/include/asio/version.hpp`, as Link's own `ConfigureAsioStandalone.cmake` derives it.
Then update the revisions above.
