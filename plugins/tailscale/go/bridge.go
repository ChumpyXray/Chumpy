// Package tsbridge runs a userspace tailscale node behind a loopback socks5 server
// for the chumpy tailscale plugin, bound to java with gomobile
package tsbridge

import (
	"context"
	"encoding/json"
	"errors"
	"net"
	"os"
	"strconv"
	"strings"
	"sync"
	"time"

	"tailscale.com/net/netmon"
	"tailscale.com/net/socks5"
	"tailscale.com/tsnet"
	"tailscale.com/types/logger"
)

var (
	mu     sync.Mutex
	server *tsnet.Server
	socks  net.Listener
)

var errNotRunning = errors.New("tailscale is not running")

func init() {
	// tsnet uploads its logs to tailscale by default
	os.Setenv("TS_NO_LOGS_NO_SUPPORT", "true")
}

// InterfaceSource lists android's network interfaces, one per line as
// name tab index tab mtu tab flags tab comma separated cidrs
type InterfaceSource interface {
	Interfaces() string
}

// SetInterfaceSource must run before Start since go cannot read interfaces on android 11 and up
func SetInterfaceSource(source InterfaceSource) {
	netmon.RegisterInterfaceGetter(func() ([]netmon.Interface, error) {
		return parseInterfaces(source.Interfaces()), nil
	})
}

// SetDefaultRoute names the interface android sends traffic through, "" when offline
// netmon reports no network on android until it is told this
func SetDefaultRoute(ifName string) {
	netmon.UpdateLastKnownDefaultRouteInterface(ifName)
}

// Start brings the node up, a running node is kept
func Start(dir, hostname string) error {
	mu.Lock()
	defer mu.Unlock()
	if server != nil {
		return nil
	}
	// logpolicy has no android default and panics once the node reaches the network
	os.Setenv("TS_LOGS_DIR", dir)
	s := &tsnet.Server{Dir: dir, Hostname: hostname, Logf: logger.Discard, UserLogf: logger.Discard}
	if err := s.Start(); err != nil {
		return err
	}
	server = s
	return nil
}

// ListenSocks serves socks5 with the given credentials on a free loopback port and returns it
// dialing fails until Start so the listener can exist before the tunnel does
func ListenSocks(user, pass string) (int, error) {
	mu.Lock()
	defer mu.Unlock()
	if socks != nil {
		socks.Close()
	}
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		return 0, err
	}
	socks = ln
	proxy := &socks5.Server{Logf: logger.Discard, Dialer: dial, Username: user, Password: pass}
	go proxy.Serve(ln)
	return ln.Addr().(*net.TCPAddr).Port, nil
}

// Stop shuts the socks listener and the node down
func Stop() {
	mu.Lock()
	defer mu.Unlock()
	if socks != nil {
		socks.Close()
		socks = nil
	}
	if server != nil {
		server.Close()
		server = nil
	}
}

// Login asks the control server for an interactive login url, Status reports it
func Login() error {
	return withClient(func(ctx context.Context, s *tsnet.Server) error {
		lc, err := s.LocalClient()
		if err != nil {
			return err
		}
		return lc.StartLoginInteractive(ctx)
	})
}

func Logout() error {
	return withClient(func(ctx context.Context, s *tsnet.Server) error {
		lc, err := s.LocalClient()
		if err != nil {
			return err
		}
		return lc.Logout(ctx)
	})
}

// Status returns json with state, authUrl, name and ips
func Status() string {
	out := map[string]any{"state": "Stopped"}
	withClient(func(ctx context.Context, s *tsnet.Server) error {
		lc, err := s.LocalClient()
		if err != nil {
			return err
		}
		st, err := lc.StatusWithoutPeers(ctx)
		if err != nil {
			return err
		}
		ips := []string{}
		for _, ip := range st.TailscaleIPs {
			ips = append(ips, ip.String())
		}
		out["state"] = st.BackendState
		out["authUrl"] = st.AuthURL
		out["ips"] = ips
		if st.Self != nil {
			out["name"] = strings.TrimSuffix(st.Self.DNSName, ".")
		}
		return nil
	})
	data, _ := json.Marshal(out)
	return string(data)
}

func dial(ctx context.Context, network, addr string) (net.Conn, error) {
	mu.Lock()
	s := server
	mu.Unlock()
	if s == nil {
		return nil, errNotRunning
	}
	return s.Dial(ctx, network, addr)
}

func withClient(f func(context.Context, *tsnet.Server) error) error {
	mu.Lock()
	s := server
	mu.Unlock()
	if s == nil {
		return errNotRunning
	}
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	return f(ctx, s)
}

func parseInterfaces(raw string) []netmon.Interface {
	var result []netmon.Interface
	for _, line := range strings.Split(raw, "\n") {
		fields := strings.Split(line, "\t")
		if len(fields) < 5 {
			continue
		}
		index, _ := strconv.Atoi(fields[1])
		mtu, _ := strconv.Atoi(fields[2])
		flags, _ := strconv.Atoi(fields[3])
		var addrs []net.Addr
		for _, cidr := range strings.Split(fields[4], ",") {
			if ip, network, err := net.ParseCIDR(cidr); err == nil {
				network.IP = ip
				addrs = append(addrs, network)
			}
		}
		result = append(result, netmon.Interface{
			Interface: &net.Interface{Index: index, MTU: mtu, Name: fields[0], Flags: net.Flags(flags)},
			AltAddrs:  addrs,
		})
	}
	return result
}
