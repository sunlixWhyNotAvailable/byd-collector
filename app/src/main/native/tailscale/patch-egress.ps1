param([string]$PatchedTailscale)
# Physical Tailscale transports only. Adapted from BYD Extend b7197f5, AGPL-3.0.
$ErrorActionPreference = 'Stop'
function Replace-Required([string]$Path, [string]$Before, [string]$After) {
    $text = [IO.File]::ReadAllText($Path)
    if (-not $text.Contains($Before)) { throw "Pinned APN3 patch anchor changed: $Path" }
    [IO.File]::WriteAllText($Path, $text.Replace($Before, $After), [Text.UTF8Encoding]::new($false))
}
$import = '"com.bydcollector/ha-tailscale/egress"'
$netns = Join-Path $PatchedTailscale 'net/netns/netns_android.go'
Replace-Required $netns '"fmt"' ('"fmt"' + "`n`t" + $import)
Replace-Required $netns 'return controlC' @'
return func(network, address string, c syscall.RawConn) error {
        if err := egress.Prepare(address); err != nil { return err }
        return controlC(network, address, c)
    }
'@
$magic = Join-Path $PatchedTailscale 'wgengine/magicsock/magicsock.go'
Replace-Required $magic '"tailscale.com/net/netns"' ('"tailscale.com/net/netns"' + "`n`t" + $import)
Replace-Required $magic 'func (c *Conn) sendUDPStd(addr netip.AddrPort, b []byte) (sent bool, err error) {' @'
func (c *Conn) sendUDPStd(addr netip.AddrPort, b []byte) (sent bool, err error) {
    if err := egress.Prepare(addr.Addr().String()); err != nil { return false, err }
'@
Replace-Required $magic 'func (c *Conn) sendUDPNetcheck(b []byte, addr netip.AddrPort) (int, error) {' @'
func (c *Conn) sendUDPNetcheck(b []byte, addr netip.AddrPort) (int, error) {
    if err := egress.Prepare(addr.Addr().String()); err != nil { return 0, err }
'@
Replace-Required $magic 'func (c *Conn) sendUDPBatch(addr epAddr, buffs [][]byte, offset int) (sent bool, err error) {' @'
func (c *Conn) sendUDPBatch(addr epAddr, buffs [][]byte, offset int) (sent bool, err error) {
    if err := egress.Prepare(addr.ap.Addr().String()); err != nil { return false, err }
'@
$netnsDialer = Join-Path $PatchedTailscale 'net/netns/netns.go'
Replace-Required $netnsDialer '"net"' ('"net"' + "`n`t" + $import)
Replace-Required $netnsDialer 'd.Control = control(logf, netMon)' 'd.Control = control(logf, netMon); if apn := egress.Resolver(); apn != nil { d.Resolver = apn; if d.ControlContext == nil { d.ControlContext = egress.NetcheckControl(d.Control) } }'
$dnsCache = Join-Path $PatchedTailscale 'net/dnscache/dnscache.go'
Replace-Required $dnsCache '"net"' ('"net"' + "`n`t" + $import)
Replace-Required $dnsCache 'func (r *Resolver) fwd() *net.Resolver {' 'func (r *Resolver) fwd() *net.Resolver { if apn := egress.Resolver(); apn != nil && (r.Forward == nil || r.Forward == net.DefaultResolver) { return apn }'
$netcheck = Join-Path $PatchedTailscale 'net/netcheck/netcheck.go'
Replace-Required $netcheck '"net"' ('"net"' + "`n`t" + $import)
# Keep the probe's cancellation context and prepare before the STUN latency timer starts.
Replace-Required $netcheck 'txID := stun.NewTxID()' @'
if err := egress.PrepareNetcheck(ctx, addr.Addr().String()); err != nil {
        c.vlogf("APN3 STUN preparation: %v", err)
        return
    }
    txID := stun.NewTxID()
'@
Replace-Required $netcheck 'dc.DialRegionTLS(ctx, reg)' 'dc.DialRegionTLS(egress.NetcheckContext(ctx), reg)'
Replace-Required $netcheck 'lookupIPAddr(ctx, n.HostName)' 'lookupIPAddr(egress.NetcheckContext(ctx), n.HostName)'
Replace-Required $netcheck 'net.DefaultResolver.LookupIPAddr' 'egress.LookupIPAddr'
Replace-Required $netcheck 'Forward:     net.DefaultResolver,' 'Forward:     egress.Resolver(),'
