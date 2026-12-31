package masque

import "crypto/tls"

// pqCurves are the hybrid post-quantum key exchange groups offered
// first, mirroring the official Cloudflare client's preferences.
var pqCurves = []tls.CurveID{
	tls.X25519MLKEM768,
	tls.SecP256r1MLKEM768,
	tls.SecP384r1MLKEM1024,
}

// defaultCurves: PQ hybrids first, then the NIST curves the official
// client also offers (P-384:P-521:P-256).
var defaultCurves = append(append([]tls.CurveID{}, pqCurves...),
	tls.CurveP384,
	tls.CurveP521,
	tls.CurveP256,
)

func isPQCurve(id tls.CurveID) bool {
	switch id {
	case tls.X25519MLKEM768, tls.SecP256r1MLKEM768, tls.SecP384r1MLKEM1024:
		return true
	}
	return false
}

// checkKeyExchange logs the negotiated key exchange. Non-PQ outcomes
// are warnings only; the tunnel must not fail solely on downgrade.
func checkKeyExchange(what string, state tls.ConnectionState) {
	if isPQCurve(state.CurveID) {
		Logf("masque: %s TLS key exchange %v (post-quantum hybrid)", what, state.CurveID)
		return
	}
	Logf("masque: WARNING: %s TLS key exchange %v is NOT post-quantum", what, state.CurveID)
}
