//go:build android

package main

import "tailscale.com/net/netmon"

func setDefaultRouteInterface(name string) {
	netmon.UpdateLastKnownDefaultRouteInterface(name)
}

func setDefaultRouteGateway(ip string) {
	netmon.UpdateLastKnownDefaultGateway(ip)
}
