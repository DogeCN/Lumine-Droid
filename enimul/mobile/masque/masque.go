// Package masque is a Cloudflare WARP client speaking the official
// MASQUE protocol (CONNECT-IP, RFC 9484) over HTTP/3 over QUIC, with
// HTTP/2 over TCP as a fallback transport. It exposes the tunnel as a
// loopback SOCKS5 server (TCP CONNECT + UDP ASSOCIATE) backed by a
// gVisor netstack wired to the CONNECT-IP packet stream.
//
// The implementation is adapted from github.com/Diniboy1123/usque
// (MIT License, © 2025 Diniboy1123; see USQUE-LICENSE.txt in this
// directory) and its companion library
// github.com/Diniboy1123/connect-ip-go. Adaptations for embedding in
// the Lumine Android app: no CLI, no os/exec hooks, no environment
// proxies, all logging routed through Logf, endpoint/mode rotation
// inside the tunnel supervisor, and WireGuard fallback removed
// entirely (MASQUE is the only transport).
package masque

import (
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"encoding/base64"
	"encoding/hex"
	"fmt"
	"log"
	"math/big"
	"time"

	"github.com/quic-go/quic-go"
)

// Logf receives log lines from the whole package. The host app
// replaces it (via SetLogger) to route into its own session log;
// the default is the standard logger.
var Logf = func(format string, args ...any) {
	log.Printf(format, args...)
}

// SetLogger installs the package log sink.
func SetLogger(f func(format string, args ...any)) {
	if f != nil {
		Logf = f
	}
}

const (
	apiURL        = "https://api.cloudflareclient.com"
	apiVersion    = "v0a4471"
	connectSNI    = "consumer-masque.cloudflareclient.com"
	connectURI    = "https://cloudflareaccess.com"
	defaultModel  = "PC"
	defaultLocale = "en_US"

	keyTypeWg     = "curve25519"
	tunTypeWg     = "wireguard"
	keyTypeMasque = "secp256r1"
	tunTypeMasque = "masque"
)

var apiHeaders = map[string]string{
	"User-Agent":        "WARP for Android",
	"CF-Client-Version": "a-6.35-4471",
	"Content-Type":      "application/json; charset=UTF-8",
	"Connection":        "Keep-Alive",
}

// MinTunnelPacketSize is the smallest QUIC packet size that still
// fits a full 1280 byte tunnel packet in one DATAGRAM frame.
const MinTunnelPacketSize uint16 = 1350

// DefaultQuicConfig returns a MASQUE-compatible QUIC configuration.
func DefaultQuicConfig(keepalivePeriod time.Duration, initialPacketSize uint16) *quic.Config {
	if initialPacketSize != 0 && initialPacketSize < MinTunnelPacketSize {
		Logf("masque: initial packet size %d is too small for 1280 byte tunnel packets, using %d", initialPacketSize, MinTunnelPacketSize)
	}
	initialPacketSize = max(initialPacketSize, MinTunnelPacketSize)
	return &quic.Config{
		EnableDatagrams:   true,
		KeepAlivePeriod:   keepalivePeriod,
		InitialPacketSize: initialPacketSize,
	}
}

// generateKeyPair creates a new ECDSA P-256 device key pair. Returns
// the DER-marshaled private key and the PKIX-marshaled public key.
func generateKeyPair() (privDER, pubDER []byte, err error) {
	privKey, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		return nil, nil, err
	}
	privDER, err = x509.MarshalECPrivateKey(privKey)
	if err != nil {
		return nil, nil, err
	}
	pubDER, err = x509.MarshalPKIXPublicKey(&privKey.PublicKey)
	if err != nil {
		return nil, nil, err
	}
	return privDER, pubDER, nil
}

// generateCert creates a 24h self-signed certificate for key requests.
func generateCert(privKey *ecdsa.PrivateKey) ([][]byte, error) {
	cert, err := x509.CreateCertificate(rand.Reader, &x509.Certificate{
		SerialNumber: big.NewInt(0),
		NotBefore:    time.Now(),
		NotAfter:     time.Now().Add(24 * time.Hour),
	}, &x509.Certificate{}, &privKey.PublicKey, privKey)
	if err != nil {
		return nil, err
	}
	return [][]byte{cert}, nil
}

// tlsConfigFor builds the client TLS config with endpoint public-key
// pinning (the endpoint cert key must equal peerPubKey).
func tlsConfigFor(privKey *ecdsa.PrivateKey, peerPubKey *ecdsa.PublicKey, cert [][]byte) *tls.Config {
	tlsConfig := &tls.Config{
		Certificates: []tls.Certificate{
			{
				Certificate: cert,
				PrivateKey:  privKey,
			},
		},
		ServerName:         connectSNI,
		NextProtos:         []string{"h3"},
		InsecureSkipVerify: true, // SNI is not the endpoint name; pinned key below is the authentication
		CurvePreferences:   defaultCurves,
	}
	tlsConfig.VerifyPeerCertificate = func(rawCerts [][]byte, _ [][]*x509.Certificate) error {
		if len(rawCerts) == 0 {
			return fmt.Errorf("endpoint sent no certificate")
		}
		cert, err := x509.ParseCertificate(rawCerts[0])
		if err != nil {
			return err
		}
		pub, ok := cert.PublicKey.(*ecdsa.PublicKey)
		if !ok {
			return x509.ErrUnsupportedAlgorithm
		}
		if !pub.Equal(peerPubKey) {
			return x509.CertificateInvalidError{
				Cert:   cert,
				Reason: 10,
				Detail: "remote endpoint has a different public key than what we trust in config",
			}
		}
		return nil
	}
	return tlsConfig
}

func generateRandomAndroidSerial() (string, error) {
	serial := make([]byte, 8)
	if _, err := rand.Read(serial); err != nil {
		return "", err
	}
	return hex.EncodeToString(serial), nil
}

func generateRandomWgPubkey() (string, error) {
	publicKey := make([]byte, 32)
	if _, err := rand.Read(publicKey); err != nil {
		return "", err
	}
	return base64.StdEncoding.EncodeToString(publicKey), nil
}

func timeAsCfString(t time.Time) string {
	return t.Format("2006-01-02T15:04:05.000-07:00")
}
