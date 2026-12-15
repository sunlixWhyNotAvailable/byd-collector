// Adapted from BYD Extend b7197f5, AGPL-3.0.
package main

/*
#include <stdlib.h>
char *collector_apn3_route(const char *value);
char *collector_apn3_state(void);
*/
import "C"
import (
	"com.bydcollector/ha-tailscale/egress"
	"context"
	"errors"
	"net"
	"unsafe"
)

func routeCallback(address string) error {
	value := C.CString(address)
	defer C.free(unsafe.Pointer(value))
	result := C.collector_apn3_route(value)
	if result == nil {
		return errors.New("APN3 route callback unavailable")
	}
	defer C.free(unsafe.Pointer(result))
	if detail := C.GoString(result); detail != "" {
		return errors.New(detail)
	}
	return nil
}

func init() {
	egress.SetPrepare(routeCallback)
	// Resolve physical bootstrap names only; tsnet keeps its internal tailnet resolver.
	egress.Source = func() string {
		state := C.collector_apn3_state()
		if state == nil {
			return "unavailable"
		}
		defer C.free(unsafe.Pointer(state))
		return C.GoString(state)
	}
	egress.ApnResolver = &net.Resolver{PreferGo: true, Dial: func(ctx context.Context, network, address string) (net.Conn, error) {
		state := C.collector_apn3_state()
		if state == nil {
			return nil, errors.New("APN3 state callback unavailable")
		}
		source := C.GoString(state)
		C.free(unsafe.Pointer(state))
		d := net.Dialer{}
		if net.ParseIP(source).To4() == nil {
			return nil, errors.New("APN3 DNS source retired")
		}
		address = "1.1.1.1:53"
		if err := egress.PrepareDNS(ctx, address); err != nil {
			return nil, err
		}
		if egress.Source() != source {
			return nil, errors.New("APN3 source changed during DNS preparation")
		}
		if network == "tcp" {
			d.LocalAddr = &net.TCPAddr{IP: net.ParseIP(source)}
		} else {
			d.LocalAddr = &net.UDPAddr{IP: net.ParseIP(source)}
		}
		return d.DialContext(ctx, network, address)
	}}
}
