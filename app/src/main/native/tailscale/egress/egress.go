// Adapted from BYD Extend b7197f5, AGPL-3.0.
// Package egress connects physical transport destinations to the Collector's APN3 route owner.
package egress

import (
	"context"
	"errors"
	"net"
	"sync"
	"syscall"
)

var mu sync.Mutex
var prepare func(string) error
var epoch uint64
var prepared = map[string]uint64{}

var networkChanged = make(chan struct{})

func Reset() {
	mu.Lock()
	close(networkChanged)
	networkChanged = make(chan struct{})
	epoch++
	prepared = map[string]uint64{}
	mu.Unlock()
}

// SetPrepare is installed once by JNI initialization. It does not replace a VPN protection hook.
func SetPrepare(f func(string) error) { mu.Lock(); prepare = f; mu.Unlock() }

// Only one background measurement may enter the route owner at a time. Real dials
// (including live DERP traffic) bypass this gate and share the same per-IP cache.
var measuring = make(chan struct{}, 1)

func enterNetcheck(ctx context.Context, changed <-chan struct{}) error {
	select {
	case <-changed:
		return errors.New("network changed while waiting for APN3 netcheck")
	case <-ctx.Done():
		return ctx.Err()
	case measuring <- struct{}{}:
		return nil
	}
}

type netcheckKey struct{}

func NetcheckContext(ctx context.Context) context.Context {
	return context.WithValue(ctx, netcheckKey{}, true)
}

// The same APN3 resolver serves both bootstrap traffic and probe nodes
// without a published IP. Only the latter wait for the measurement slot.
func PrepareDNS(ctx context.Context, address string) error {
	if ctx.Value(netcheckKey{}) == true {
		return prepareAddress(ctx, address)
	}
	return Prepare(address)
}

// Preserve Android's existing socket control, including VPN protection.
func NetcheckControl(control func(string, string, syscall.RawConn) error) func(context.Context, string, string, syscall.RawConn) error {
	return func(ctx context.Context, network, address string, c syscall.RawConn) error {
		if ctx.Value(netcheckKey{}) == true {
			if err := PrepareNetcheck(ctx, address); err != nil {
				return err
			}
		}
		return control(network, address, c)
	}
}

func PrepareNetcheck(ctx context.Context, address string) error {
	if err := ctx.Err(); err != nil {
		return err
	}
	if Source == nil || Source() == "" {
		// The regular socket hook still performs the normal network checks.
		return nil
	}
	return prepareAddress(ctx, address)
}

func Prepare(address string) error { return prepareAddress(nil, address) }

func prepareAddress(probe context.Context, address string) error {
	host, _, err := net.SplitHostPort(address)
	if err == nil {
		address = host
	}
	ip := net.ParseIP(address)
	if ip == nil || ip.IsLoopback() || ip.IsUnspecified() {
		return nil
	}
	mu.Lock()
	f := prepare
	generation, changed := epoch, networkChanged
	done, ok := prepared[address]
	mu.Unlock()
	if ok && done == generation {
		return nil
	}
	if probe != nil {
		if ip.To4() == nil {
			return &net.AddrError{Err: "APN3 netcheck requires IPv4", Addr: address}
		}
		if err := enterNetcheck(probe, changed); err != nil {
			return err
		}
		defer func() { <-measuring }()
		if err := probe.Err(); err != nil {
			return err
		}
		mu.Lock()
		retired := epoch != generation
		done, ok = prepared[address]
		mu.Unlock()
		if retired {
			return errors.New("network changed while waiting for APN3 netcheck")
		}
		if ok && done == generation {
			return nil
		}
	}
	if f != nil {
		if probe == nil && ip.To4() == nil && Source != nil && Source() != "" {
			return errors.New("APN3 requires IPv4")
		}
		if err := f(address); err != nil {
			return err
		}
		mu.Lock()
		if epoch != generation {
			mu.Unlock()
			return errors.New("network changed during destination preparation")
		}
		prepared[address] = generation
		mu.Unlock()
		if probe != nil {
			return probe.Err()
		}
	}
	return nil
}

var Source func() string
var ApnResolver *net.Resolver

func Resolver() *net.Resolver {
	if Source != nil && Source() != "" {
		return ApnResolver
	}
	return nil
}

func LookupIPAddr(ctx context.Context, host string) ([]net.IPAddr, error) {
	r := Resolver()
	if r == nil {
		r = net.DefaultResolver
	}
	return r.LookupIPAddr(ctx, host)
}
