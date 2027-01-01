package main

import (
	"fmt"
	"log"
	"net"
	"sort"
	"strconv"
	"strings"
)

// privateIPv4s are the PC's addresses on home networks, including a phone's USB tethering.
func privateIPv4s() []string {
	var out []string
	interfaces, err := net.Interfaces()
	if err != nil {
		return nil
	}
	for _, in := range interfaces {
		if in.Flags&net.FlagUp == 0 || in.Flags&net.FlagLoopback != 0 {
			continue
		}
		addrs, err := in.Addrs()
		if err != nil {
			continue
		}
		for _, a := range addrs {
			if ipnet, ok := a.(*net.IPNet); ok {
				if ip := ipnet.IP.To4(); ip != nil && ip.IsPrivate() {
					out = append(out, ip.String())
				}
			}
		}
	}
	sort.Strings(out)
	return out
}

// addresses is where a phone can try to reach the PC: home network first, then the public one.
func addresses(port int, public string) []string {
	out := []string{}
	for _, ip := range privateIPv4s() {
		out = append(out, fmt.Sprintf("http://%s:%d", ip, port))
	}
	if public != "" {
		out = append(out, strings.TrimRight(public, "/"))
	}
	return out
}

const (
	discoverAsk    = "LUMORA1?"
	discoverAnswer = "LUMORA1!"
)

// discover answers phones looking for a location they are paired with, for when the PC's address
// changed or a USB cable made a new network. It gives away only the port; the phone still has to
// prove the answer is really this PC with a sealed request.
func discover(cfg *Config, port int) (stop func()) {
	conn, err := net.ListenUDP("udp4", &net.UDPAddr{Port: port})
	if err != nil {
		log.Printf("discovery is off: %v", err)
		return func() {}
	}
	go answer(cfg, port, conn)
	return func() { conn.Close() }
}

func answer(cfg *Config, port int, conn *net.UDPConn) {
	buf := make([]byte, 256)
	for {
		n, from, err := conn.ReadFromUDP(buf)
		if err != nil {
			return
		}
		id, ok := strings.CutPrefix(string(buf[:n]), discoverAsk)
		if !ok || !from.IP.IsPrivate() && !from.IP.IsLinkLocalUnicast() {
			continue
		}
		cfg.mu.Lock()
		known := cfg.location(id) != nil
		cfg.mu.Unlock()
		if known {
			conn.WriteToUDP([]byte(discoverAnswer+id+" "+strconv.Itoa(port)), from)
		}
	}
}
