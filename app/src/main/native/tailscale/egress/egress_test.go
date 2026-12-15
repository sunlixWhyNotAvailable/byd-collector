package egress

import (
	"context"
	"errors"
	"testing"
	"time"
)

func TestBusyNetcheckAdmitsOrdinaryDialAndCancelsWaitingProbes(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), time.Second)
	defer cancel()
	if err := enterNetcheck(ctx, networkChanged); err != nil {
		t.Fatal(err)
	}
	defer func() { <-measuring }()

	// Exercise admission only. There is no JNI connection on the host.
	const peer = "192.0.2.10:443"
	dial := make(chan error, 1)
	go func() {
		if err := PrepareDNS(ctx, peer); err != nil {
			dial <- err
			return
		}
		dial <- Prepare(peer)
	}()
	select {
	case err := <-dial:
		if err != nil {
			t.Fatal(err)
		}
	case <-ctx.Done():
		t.Fatal("live dial blocked by measurement")
	}
	probe, stop := context.WithTimeout(ctx, 20*time.Millisecond)
	defer stop()
	if err := PrepareDNS(NetcheckContext(probe), peer); !errors.Is(err, context.DeadlineExceeded) {
		t.Fatalf("second probe bypassed the gate: %v", err)
	}
	oldNetwork := networkChanged
	Reset()
	if err := enterNetcheck(ctx, oldNetwork); err == nil || ctx.Err() != nil {
		t.Fatalf("retired network did not abort the wait: %v", err)
	}
}
