#!/usr/bin/env bash
# rebuilds libs/tsnet.aar from go/ with gomobile
# needs go, an android sdk with an ndk, and ANDROID_HOME set
set -euo pipefail
cd "$(dirname "$0")/go"
export PATH="$(go env GOPATH)/bin:$PATH"
# only the first run resolves versions, later runs keep the go.mod pins
if ! grep -q tailscale.com go.mod; then
    go get tailscale.com golang.org/x/mobile/bind
fi
go mod download
go install golang.org/x/mobile/cmd/gomobile golang.org/x/mobile/cmd/gobind
gomobile init
gomobile bind -target=android/arm64,android/arm,android/amd64 -androidapi 26 \
    -javapkg slop.miho.chumpy.plugin.tailscale.go -ldflags="-s -w" -trimpath \
    -o ../libs/tsnet.aar .
rm -f ../libs/tsnet-sources.jar
