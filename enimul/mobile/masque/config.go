package masque

import (
	"context"
	"crypto/ecdsa"
	"crypto/tls"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"encoding/pem"
	"fmt"
	"net"
	"net/netip"
	"os"
	"path/filepath"
	"strings"
)

// Config is the persisted MASQUE device registration. It holds the
// device private key, so the file must stay owner-only (0600).
type Config struct {
	PrivateKey     string `json:"private_key"`      // base64 DER ECDSA private key
	EndpointV4     string `json:"endpoint_v4"`      // MASQUE endpoint IPv4 (no port)
	EndpointV6     string `json:"endpoint_v6"`      // MASQUE endpoint IPv6 (no brackets/port)
	EndpointH2V4   string `json:"endpoint_h2_v4"`   // HTTP/2 fallback IPv4
	EndpointH2V6   string `json:"endpoint_h2_v6"`   // HTTP/2 fallback IPv6
	EndpointPubKey string `json:"endpoint_pub_key"` // PEM ECDSA public key to pin
	ID             string `json:"id"`               // device registration ID
	AccessToken    string `json:"access_token"`
	IPv4           string `json:"ipv4"` // tunnel interface IPv4
	IPv6           string `json:"ipv6"` // tunnel interface IPv6
}

const defaultEndpointH2V4 = "162.159.198.2"

// valid reports whether the config is complete enough to connect.
func (c *Config) valid() bool {
	return c != nil &&
		c.PrivateKey != "" &&
		c.EndpointPubKey != "" &&
		c.IPv4 != "" &&
		(c.EndpointV4 != "" || c.EndpointV6 != "" || c.EndpointH2V4 != "")
}

// loadConfig reads a Config JSON file.
func loadConfig(path string) (*Config, error) {
	data, err := os.ReadFile(path)
	if err != nil {
		return nil, err
	}
	var cfg Config
	if err := json.Unmarshal(data, &cfg); err != nil {
		return nil, fmt.Errorf("parse masque config: %w", err)
	}
	if !cfg.valid() {
		return nil, fmt.Errorf("masque config %s is incomplete", path)
	}
	return &cfg, nil
}

// saveConfig writes the config atomically (temp file + rename) with
// 0600 permissions: it contains the device private key.
func (c *Config) saveConfig(path string) error {
	data, err := json.MarshalIndent(c, "", "  ")
	if err != nil {
		return err
	}
	dir := filepath.Dir(path)
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return err
	}
	tmp, err := os.CreateTemp(dir, ".config-*.tmp")
	if err != nil {
		return err
	}
	tmpName := tmp.Name()
	defer os.Remove(tmpName) // no-op after rename
	if err := tmp.Chmod(0o600); err != nil {
		tmp.Close()
		return err
	}
	if _, err := tmp.Write(data); err != nil {
		tmp.Close()
		return err
	}
	if err := tmp.Close(); err != nil {
		return err
	}
	return os.Rename(tmpName, path)
}

// LoadOrRegister returns the persisted registration at path, or
// creates and persists a fresh one when missing/invalid. Registration
// performs two HTTPS calls to the Cloudflare account API.
func LoadOrRegister(ctx context.Context, path string) (*Config, error) {
	if cfg, err := loadConfig(path); err == nil {
		return cfg, nil
	}
	Logf("masque: no valid registration at %s; registering a new device", path)
	cfg, err := registerDevice(ctx)
	if err != nil {
		return nil, err
	}
	if err := cfg.saveConfig(path); err != nil {
		return nil, fmt.Errorf("save masque config: %w", err)
	}
	Logf("masque: registration saved to %s (device %s)", path, cfg.ID)
	return cfg, nil
}

// registerDevice runs the register + MASQUE key enroll exchange and
// assembles the persisted Config.
func registerDevice(ctx context.Context) (*Config, error) {
	account, err := apiRegister(ctx, defaultModel, defaultLocale)
	if err != nil {
		return nil, fmt.Errorf("masque register: %w", err)
	}
	privDER, pubDER, err := generateKeyPair()
	if err != nil {
		return nil, fmt.Errorf("masque keygen: %w", err)
	}
	updated, err := apiEnrollKey(ctx, account.ID, account.Token, pubDER, "Lumine Android")
	if err != nil {
		return nil, fmt.Errorf("masque enroll: %w", err)
	}
	if len(updated.Config.Peers) == 0 {
		return nil, fmt.Errorf("masque enroll: response has no peers")
	}
	peer := updated.Config.Peers[0]
	cfg := &Config{
		PrivateKey:     base64.StdEncoding.EncodeToString(privDER),
		EndpointV4:     stripEndpointPort(peer.Endpoint.V4),
		EndpointV6:     stripEndpointPort(peer.Endpoint.V6),
		EndpointH2V4:   defaultEndpointH2V4,
		EndpointPubKey: peer.PublicKey,
		ID:             updated.ID,
		AccessToken:    account.Token,
		IPv4:           updated.Config.Interface.Addresses.V4,
		IPv6:           updated.Config.Interface.Addresses.V6,
	}
	if !cfg.valid() {
		return nil, fmt.Errorf("masque enroll: incomplete config assembled")
	}
	return cfg, nil
}

// stripEndpointPort reduces a registration endpoint string such as
// "162.159.192.1:2408" or "[2606:4700:d0::101]:2408" to the bare IP.
func stripEndpointPort(s string) string {
	s = strings.TrimSpace(s)
	if s == "" {
		return ""
	}
	if host, _, err := net.SplitHostPort(s); err == nil {
		return host
	}
	return strings.Trim(s, "[]")
}

// privateKey parses the stored ECDSA private key.
func (c *Config) privateKey() (*ecdsa.PrivateKey, error) {
	der, err := base64.StdEncoding.DecodeString(c.PrivateKey)
	if err != nil {
		return nil, fmt.Errorf("decode private key: %w", err)
	}
	key, err := x509.ParseECPrivateKey(der)
	if err != nil {
		return nil, fmt.Errorf("parse private key: %w", err)
	}
	return key, nil
}

// endpointPubKey parses the pinned endpoint public key (PEM).
func (c *Config) endpointPubKey() (*ecdsa.PublicKey, error) {
	block, _ := pem.Decode([]byte(c.EndpointPubKey))
	if block == nil {
		return nil, fmt.Errorf("decode endpoint public key")
	}
	pub, err := x509.ParsePKIXPublicKey(block.Bytes)
	if err != nil {
		return nil, fmt.Errorf("parse endpoint public key: %w", err)
	}
	ecPub, ok := pub.(*ecdsa.PublicKey)
	if !ok {
		return nil, fmt.Errorf("endpoint public key is not ECDSA")
	}
	return ecPub, nil
}

// Endpoint is one MASQUE server candidate.
type Endpoint struct {
	Addr  net.Addr // *net.UDPAddr for HTTP/3, *net.TCPAddr for HTTP/2
	HTTP2 bool
	Label string
}

func (e Endpoint) String() string { return e.Label }

// Endpoints returns the connection candidates in preference order:
// HTTP/3 over UDP 443 to the registered endpoints first, then
// HTTP/2 over TCP 443 (which survives networks filtering UDP).
func (c *Config) Endpoints() []Endpoint {
	var out []Endpoint
	seen := make(map[string]struct{})
	add := func(label string, addr net.Addr, http2 bool) {
		key := fmt.Sprintf("%t|%s", http2, addr.String())
		if _, dup := seen[key]; dup {
			return
		}
		seen[key] = struct{}{}
		out = append(out, Endpoint{Addr: addr, HTTP2: http2, Label: label})
	}
	if ip, err := netip.ParseAddr(c.EndpointV4); err == nil {
		add("h3 "+c.EndpointV4, &net.UDPAddr{IP: ip.AsSlice(), Port: 443}, false)
	}
	if ip, err := netip.ParseAddr(c.EndpointV6); err == nil {
		add("h3 ["+c.EndpointV6+"]", &net.UDPAddr{IP: ip.AsSlice(), Port: 443}, false)
	}
	h2v4 := c.EndpointH2V4
	if h2v4 == "" {
		h2v4 = defaultEndpointH2V4
	}
	if ip, err := netip.ParseAddr(h2v4); err == nil && ip.Is4() {
		add("h2 "+h2v4, &net.TCPAddr{IP: ip.AsSlice(), Port: 443}, true)
	}
	if ip, err := netip.ParseAddr(c.EndpointH2V6); err == nil && ip.Is6() {
		add("h2 ["+c.EndpointH2V6+"]", &net.TCPAddr{IP: ip.AsSlice(), Port: 443}, true)
	}
	return out
}

// TunnelAddrs returns the interface addresses to install on the
// netstack device.
func (c *Config) TunnelAddrs() []netip.Addr {
	var out []netip.Addr
	for _, s := range []string{c.IPv4, c.IPv6} {
		if ip, err := netip.ParseAddr(s); err == nil {
			out = append(out, ip)
		}
	}
	return out
}

// ClientTLSConfig builds the pinned client TLS configuration for
// this registration (fresh self-signed cert per call).
func (c *Config) ClientTLSConfig() (*tls.Config, error) {
	privKey, err := c.privateKey()
	if err != nil {
		return nil, err
	}
	peerPubKey, err := c.endpointPubKey()
	if err != nil {
		return nil, err
	}
	cert, err := generateCert(privKey)
	if err != nil {
		return nil, fmt.Errorf("generate client cert: %w", err)
	}
	return tlsConfigFor(privKey, peerPubKey, cert), nil
}
