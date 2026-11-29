# Chumpy plugin template

A minimal, working Chumpy plugin to copy when you build your own.

A Chumpy plugin is a separate Android app that gives Chumpy one extra Xray
outbound and the list of domains and addresses to send to it. Chumpy keeps the
plugin sandboxed: only Chumpy can bind it, it never sees Chumpy's servers or
subscriptions, and its traffic always leaves through the server the user picked.
WARP (`plugins/warp`) and Tailscale (`plugins/tailscale`) are built the same way.

## Table of Contents

- [Background](#background)
- [Install](#install)
- [Usage](#usage)
- [API](#api)
- [Contributing](#contributing)
- [License](#license)

## Background

Chumpy finds plugins by the `slop.miho.chumpy.PLUGIN` service action. When the
tunnel starts it binds every plugin the user turned on, asks each for its
outbound, merges them into the Xray config, starts the tunnel and then tells
each plugin the tunnel is up. When the tunnel stops it unbinds them.

Two kinds of plugin exist:

- **Route plugins** (like Tailscale) get only the traffic in their route list.
- **Exit plugins** (like WARP) carry all proxied traffic after the user's server,
  and their route list is what skips them.

The plugin is listed in Chumpy as **Official** when it is signed with the same
key as the Chumpy build, and as **External** otherwise. External plugins need the
user's approval, and Chumpy turns them off if their signing key changes.

This template depends on the `plugin-api` and `plugin-ui` modules in this
repository. `plugin-ui` is optional: it gives your settings screen Chumpy's look.

## Install

Copy the template inside a Chumpy checkout and give it its own identity:

```sh
cp -r plugins/template plugins/myplugin
```

Then, in `plugins/myplugin`:

1. Set `namespace` and `applicationId` in `build.gradle.kts` to your own package.
2. Move the Kotlin sources to that package and update their `package` lines.
3. Rename the strings in `src/main/res/values/strings.xml`.
4. Replace `ic_plugin_glyph.xml` and the launcher layers with your own logo.

Add the module to `settings.gradle.kts`:

```kotlin
include(":plugins:myplugin")
```

## Usage

Build and install it next to Chumpy:

```sh
./gradlew :plugins:myplugin:assembleDebug
adb install plugins/myplugin/build/outputs/apk/debug/myplugin-debug.apk
```

In Chumpy, open Settings, Connection, Plugins. Tap the plugin's tile to turn it
on, long press it to open its settings, then reconnect.

The template points Chumpy at a SOCKS proxy on `127.0.0.1:1080` and sends
`example.com` to it. Replace `TemplateService.outbound()` with your own proxy,
and start whatever the plugin runs in `onTunnelUp()`.

## API

### Manifest

| Entry | Where | Meaning |
| --- | --- | --- |
| `slop.miho.chumpy.PLUGIN` | service intent filter | Marks the plugin service |
| `slop.miho.chumpy.permission.HOST` | service `android:permission` | Required. Only Chumpy holds it, so only Chumpy can bind you |
| `android:label` | service | The short name Chumpy shows |
| `slop.miho.chumpy.plugin.ICON` | service meta-data | A white monochrome logo Chumpy tints with its theme |
| `slop.miho.chumpy.plugin.EXIT` | service meta-data | `true` for an exit plugin |
| `slop.miho.chumpy.PLUGIN_SETTINGS` | activity intent filter | The screen opened by a long press |

Chumpy refuses a plugin service that is not protected by the HOST permission.

### `ChumpyPluginService`

Extend it and override:

- `outbound(): JSONObject`, required. Called once per tunnel start.
- `onTunnelUp()`, optional. The tunnel is up, so your own sockets now go through
  the user's server.
- `status(): PluginStatus`, optional. `ready = false` shows the summary in red in
  Chumpy's plugin list.

Release work in `onUnbind`. Return `true` from it if you override it, so Android
keeps calling it after a rebind.

### The outbound answer

```json
{
  "outbound": { "protocol": "socks", "settings": { "servers": [{ "address": "127.0.0.1", "port": 1080 }] } },
  "routes": ["domain:example.com", "1.2.3.0/24"],
  "dns": "tcp://100.100.100.100"
}
```

- `outbound`: an Xray outbound without a tag. Only `socks` pointing at `127.0.0.1`
  or `::1`, or `wireguard`, is accepted. Chumpy rebuilds it, sets its own tag, drops
  any `proxySettings`, `streamSettings` or `mux`, and dials WireGuard through the
  user's server.
- `routes`: Xray routing entries, the same spellings as Chumpy's custom routing
  (`domain:`, `full:`, `geosite:`, `geoip:`, plain IPs and CIDRs). Only strings count.
- `dns`: optional, an IP-address resolver for the domains in `routes`. Chumpy then
  answers the user's DNS itself and sends those names to it through your outbound.

`PluginRoutes` stores a user-editable route list for you, and `RoutesRow` from
`plugin-ui` edits it.

## Contributing

Questions and pull requests are welcome in the
[Chumpy issues](https://github.com/ChumpyXray/Chumpy/issues).

## License

[MIT](../../LICENSE) © Miho
