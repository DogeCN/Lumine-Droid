package core

import (
	"bytes"
	"crypto/aes"
	"crypto/cipher"
	"encoding/binary"
	"encoding/hex"
	"testing"
)

func buildClientHelloRecordForSniff(sni string) []byte {
	name := []byte(sni)
	entry := []byte{0x00, byte(len(name) >> 8), byte(len(name))}
	entry = append(entry, name...)
	sniData := []byte{byte(len(entry) >> 8), byte(len(entry))}
	sniData = append(sniData, entry...)
	ext := []byte{0x00, 0x00, byte(len(sniData) >> 8), byte(len(sniData))}
	ext = append(ext, sniData...)

	body := []byte{0x03, 0x03}                  // legacy_version
	body = append(body, make([]byte, 32)...)    // random
	body = append(body, 0x00)                   // session_id len
	body = append(body, 0x00, 0x02, 0x13, 0x01) // cipher_suites
	body = append(body, 0x01, 0x00)             // compression_methods
	body = append(body, byte(len(ext)>>8), byte(len(ext)))
	body = append(body, ext...)

	handshake := []byte{0x01, byte(len(body) >> 16), byte(len(body) >> 8), byte(len(body))}
	handshake = append(handshake, body...)

	// QUIC CRYPTO carries the raw handshake message, no TLS record header.
	return handshake
}

func appendQUICVarintForTest(dst []byte, v uint64) []byte {
	switch {
	case v < 0x40:
		return append(dst, byte(v))
	case v < 0x4000:
		return binary.BigEndian.AppendUint16(dst, uint16(v)|0x4000)
	case v < 0x40000000:
		return binary.BigEndian.AppendUint32(dst, uint32(v)|0x80000000)
	default:
		return binary.BigEndian.AppendUint64(dst, v|0xc000000000000000)
	}
}

// buildQUICInitialForTest constructs a protected QUIC v1 Initial packet
// carrying one CRYPTO frame (plus the given frame prefix, e.g. ACK).
func buildQUICInitialForTest(t *testing.T, dcid []byte, pn uint64, framePrefix, cryptoData []byte, cryptoOffset uint64) []byte {
	t.Helper()

	frames := append([]byte(nil), framePrefix...)
	frames = append(frames, 0x06)
	frames = appendQUICVarintForTest(frames, cryptoOffset)
	frames = appendQUICVarintForTest(frames, uint64(len(cryptoData)))
	frames = append(frames, cryptoData...)
	for len(frames) < 64 {
		frames = append(frames, 0x00)
	}

	const pnLen = 1
	header := []byte{0xC0 | byte(pnLen-1)}
	header = binary.BigEndian.AppendUint32(header, quicVersion1)
	header = append(header, byte(len(dcid)))
	header = append(header, dcid...)
	header = append(header, 0) // source connection ID length
	header = appendQUICVarintForTest(header, 0)
	header = appendQUICVarintForTest(header, uint64(pnLen+len(frames)+16)) // +16 AEAD tag
	pnOffset := len(header)

	pnBytes := make([]byte, pnLen)
	for i := pnLen - 1; i >= 0; i-- {
		pnBytes[i] = byte(pn)
		pn >>= 8
	}

	initialSecret := hkdfExtractSHA256(quicV1InitialSalt, dcid)
	clientSecret := quicExpandLabel(initialSecret, "client in", 32)
	key := quicExpandLabel(clientSecret, "quic key", 16)
	iv := quicExpandLabel(clientSecret, "quic iv", 12)
	hpKey := quicExpandLabel(clientSecret, "quic hp", 16)

	nonce := append([]byte(nil), iv...)
	// pn was consumed above; recompute from pnBytes.
	var pnValue uint64
	for _, c := range pnBytes {
		pnValue = pnValue<<8 | uint64(c)
	}
	var pnBE [12]byte
	binary.BigEndian.PutUint64(pnBE[4:], pnValue)
	for i := range nonce {
		nonce[i] ^= pnBE[i]
	}

	block, err := aes.NewCipher(key)
	if err != nil {
		t.Fatal(err)
	}
	gcm, err := cipher.NewGCM(block)
	if err != nil {
		t.Fatal(err)
	}
	aad := append(append([]byte(nil), header...), pnBytes...)
	ciphertext := gcm.Seal(nil, nonce, frames, aad)

	pkt := append(append(append([]byte(nil), header...), pnBytes...), ciphertext...)

	hpBlock, err := aes.NewCipher(hpKey)
	if err != nil {
		t.Fatal(err)
	}
	var mask [16]byte
	hpBlock.Encrypt(mask[:], pkt[pnOffset+4:pnOffset+20])
	pkt[0] ^= mask[0] & 0x0f
	for i := 0; i < pnLen; i++ {
		pkt[pnOffset+i] ^= mask[1+i]
	}
	return pkt
}

func TestExtractQUICSNI(t *testing.T) {
	record := buildClientHelloRecordForSniff("arena.ai")
	dcid := []byte{0x83, 0x94, 0x94, 0x7b, 0xf7, 0x96, 0xd2, 0x46}

	pkt := buildQUICInitialForTest(t, dcid, 0, []byte{0x00, 0x00, 0x00, 0x00}, record, 0)
	if !LooksLikeQUICInitial(pkt) {
		t.Fatal("constructed packet must look like a QUIC Initial")
	}
	sni, ok := ExtractQUICSNI([][]byte{pkt})
	if !ok || sni != "arena.ai" {
		t.Fatalf("ExtractQUICSNI single packet = (%q, %v), want (arena.ai, true)", sni, ok)
	}

	// ACK frame (largest=0, delay=0, rangeCount=0, firstRange=0) before CRYPTO.
	ackPrefix := []byte{0x02, 0x00, 0x00, 0x00, 0x00}
	pktAck := buildQUICInitialForTest(t, dcid, 7, ackPrefix, record, 0)
	if sni, ok := ExtractQUICSNI([][]byte{pktAck}); !ok || sni != "arena.ai" {
		t.Fatalf("ExtractQUICSNI with ACK frame = (%q, %v), want (arena.ai, true)", sni, ok)
	}
}

func TestExtractQUICSNISplitAcrossPackets(t *testing.T) {
	record := buildClientHelloRecordForSniff("www.example.com")
	dcid := []byte{0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08}
	split := 40
	first := buildQUICInitialForTest(t, dcid, 0, nil, record[:split], 0)
	second := buildQUICInitialForTest(t, dcid, 1, nil, record[split:], uint64(split))

	if _, ok := ExtractQUICSNI([][]byte{first}); ok {
		t.Fatal("incomplete ClientHello must not yield SNI")
	}
	if _, ok := ExtractQUICSNI([][]byte{second}); ok {
		t.Fatal("tail-only packets must not yield SNI")
	}
	sni, ok := ExtractQUICSNI([][]byte{first, second})
	if !ok || sni != "www.example.com" {
		t.Fatalf("ExtractQUICSNI split = (%q, %v), want (www.example.com, true)", sni, ok)
	}
}

func TestQUICSniffRejectsNonInitial(t *testing.T) {
	if LooksLikeQUICInitial([]byte{0x40, 0x00, 0x00, 0x00, 0x01}) {
		t.Fatal("short-header packet must not look like Initial")
	}
	if LooksLikeQUICInitial(bytes.Repeat([]byte{0xff}, 64)) {
		t.Fatal("unknown version must not look like Initial")
	}
	if _, ok := ExtractQUICSNI([][]byte{bytes.Repeat([]byte{0xab}, 64)}); ok {
		t.Fatal("garbage must not yield SNI")
	}
	if _, ok := ExtractQUICSNI(nil); ok {
		t.Fatal("no datagrams must not yield SNI")
	}
	// Truncated real-looking Initial.
	record := buildClientHelloRecordForSniff("arena.ai")
	pkt := buildQUICInitialForTest(t, []byte{1, 2, 3, 4, 5, 6, 7, 8}, 0, nil, record, 0)
	if _, ok := ExtractQUICSNI([][]byte{pkt[:24]}); ok {
		t.Fatal("truncated Initial must not yield SNI")
	}
}

// The tests below pin key derivation to RFC 9001 Appendix A.1 (v1)
// and RFC 9369 Appendix A.1 (v2) intermediate values, and decryption
// to the RFC 9369 Appendix A.2 protected sample packet (ClientHello
// SNI "example.com", DCID 0x8394c8f03e515708). Unlike the synthetic
// builder above, these vectors validate the salt, HKDF labels,
// header-protection sample offset, and AEAD nonce construction
// independently of this package's own code.

// RFC 9369 Appendix A.2 client Initial (QUIC v2) protected packet.
const rfc9369ClientInitialHex = "d76b3343cf088394c8f03e5157080000449ea0c95e82ffe67b6abcdb4298b485" +
	"dd04de806071bf03dceebfa162e75d6c96058bdbfb127cdfcbf903388e99ad04" +
	"9f9a3dd4425ae4d0992cfff18ecf0fdb5a842d09747052f17ac2053d21f57c5d" +
	"250f2c4f0e0202b70785b7946e992e58a59ac52dea6774d4f03b55545243cf1a" +
	"12834e3f249a78d395e0d18f4d766004f1a2674802a747eaa901c3f10cda5500" +
	"cb9122faa9f1df66c392079a1b40f0de1c6054196a11cbea40afb6ef5253cd68" +
	"18f6625efce3b6def6ba7e4b37a40f7732e093daa7d52190935b8da58976ff33" +
	"12ae50b187c1433c0f028edcc4c2838b6a9bfc226ca4b4530e7a4ccee1bfa2a3" +
	"d396ae5a3fb512384b2fdd851f784a65e03f2c4fbe11a53c7777c023462239dd" +
	"6f7521a3f6c7d5dd3ec9b3f233773d4b46d23cc375eb198c63301c21801f6520" +
	"bcfb7966fc49b393f0061d974a2706df8c4a9449f11d7f3d2dcbb90c6b877045" +
	"636e7c0c0fe4eb0f697545460c806910d2c355f1d253bc9d2452aaa549e27a1f" +
	"ac7cf4ed77f322e8fa894b6a83810a34b361901751a6f5eb65a0326e07de7c12" +
	"16ccce2d0193f958bb3850a833f7ae432b65bc5a53975c155aa4bcb4f7b2c4e5" +
	"4df16efaf6ddea94e2c50b4cd1dfe06017e0e9d02900cffe1935e0491d77ffb4" +
	"fdf85290fdd893d577b1131a610ef6a5c32b2ee0293617a37cbb08b847741c3b" +
	"8017c25ca9052ca1079d8b78aebd47876d330a30f6a8c6d61dd1ab5589329de7" +
	"14d19d61370f8149748c72f132f0fc99f34d766c6938597040d8f9e2bb522ff9" +
	"9c63a344d6a2ae8aa8e51b7b90a4a806105fcbca31506c446151adfeceb51b91" +
	"abfe43960977c87471cf9ad4074d30e10d6a7f03c63bd5d4317f68ff325ba3bd" +
	"80bf4dc8b52a0ba031758022eb025cdd770b44d6d6cf0670f4e990b22347a7db" +
	"848265e3e5eb72dfe8299ad7481a408322cac55786e52f633b2fb6b614eaed18" +
	"d703dd84045a274ae8bfa73379661388d6991fe39b0d93debb41700b41f90a15" +
	"c4d526250235ddcd6776fc77bc97e7a417ebcb31600d01e57f32162a8560cacc" +
	"7e27a096d37a1a86952ec71bd89a3e9a30a2a26162984d7740f81193e8238e61" +
	"f6b5b984d4d3dfa033c1bb7e4f0037febf406d91c0dccf32acf423cfa1e70710" +
	"10d3f270121b493ce85054ef58bada42310138fe081adb04e2bd901f2f13458b" +
	"3d6758158197107c14ebb193230cd1157380aa79cae1374a7c1e5bbcb80ee23e" +
	"06ebfde206bfb0fcbc0edc4ebec309661bdd908d532eb0c6adc38b7ca7331dce" +
	"8dfce39ab71e7c32d318d136b6100671a1ae6a6600e3899f31f0eed19e3417d1" +
	"34b90c9058f8632c798d4490da4987307cba922d61c39805d072b589bd52fdf1" +
	"e86215c2d54e6670e07383a27bbffb5addf47d66aa85a0c6f9f32e59d85a44dd" +
	"5d3b22dc2be80919b490437ae4f36a0ae55edf1d0b5cb4e9a3ecabee93dfc6e3" +
	"8d209d0fa6536d27a5d6fbb17641cde27525d61093f1b28072d111b2b4ae5f89" +
	"d5974ee12e5cf7d5da4d6a31123041f33e61407e76cffcdcfd7e19ba58cf4b53" +
	"6f4c4938ae79324dc402894b44faf8afbab35282ab659d13c93f70412e85cb19" +
	"9a37ddec600545473cfb5a05e08d0b209973b2172b4d21fb69745a262ccde96b" +
	"a18b2faa745b6fe189cf772a9f84cbfc"

func TestExtractQUICSNIRFC9369Sample(t *testing.T) {
	pkt, err := hex.DecodeString(rfc9369ClientInitialHex)
	if err != nil {
		t.Fatalf("decode RFC9369 sample: %v", err)
	}
	if len(pkt) != 1200 {
		t.Fatalf("RFC9369 sample length = %d bytes, want 1200 (transcription?)", len(pkt))
	}
	if !LooksLikeQUICInitial(pkt) {
		t.Fatal("RFC9369 sample must look like a QUIC Initial")
	}
	sni, ok := ExtractQUICSNI([][]byte{pkt})
	if !ok || sni != "example.com" {
		t.Fatalf("ExtractQUICSNI(RFC9369 sample) = (%q, %v), want (example.com, true)", sni, ok)
	}
}

// RFC 9001 A.1 / RFC 9369 A.1 intermediate values for
// DCID 0x8394c8f03e515708, plus the header-protection masks from
// A.2 for the published samples. This pins the initial salt, the
// "client in" secret, and the key/iv/hp labels for both versions.
func TestQUICKeyDerivationMatchesRFC(t *testing.T) {
	dcid, _ := hex.DecodeString("8394c8f03e515708")
	for _, tc := range []struct {
		name      string
		salt      []byte
		keyLabel  string
		ivLabel   string
		hpLabel   string
		wantInit  string
		wantKey   string
		wantIV    string
		wantHP    string
		sampleHex string
		wantMask  string // first 5 bytes of AES-ECB(hp, sample)
	}{
		{name: "v1", salt: quicV1InitialSalt, keyLabel: "quic key", ivLabel: "quic iv", hpLabel: "quic hp",
			wantInit:  "7db5df06e7a69e432496adedb00851923595221596ae2ae9fb8115c1e9ed0a44",
			wantKey:   "1f369613dd76d5467730efcbe3b1a22d",
			wantIV:    "fa044b2f42a3fd3b46fb255c",
			wantHP:    "9f50449e04a0e810283a1e9933adedd2",
			sampleHex: "d1b1c98dd7689fb8ec11d242b123dc9b", wantMask: "437b9aec36"},
		{name: "v2", salt: quicV2InitialSalt, keyLabel: "quicv2 key", ivLabel: "quicv2 iv", hpLabel: "quicv2 hp",
			wantInit:  "2062e8b3cd8d52092614b8071d0aa1fb7c2e3ac193f78b280e72d8f5751f6aba",
			wantKey:   "8b1a0bc121284290a29e0971b5cd045d",
			wantIV:    "91f73e2351d8fa91660e909f",
			wantHP:    "45b95e15235d6f45a6b19cbcb0294ba9",
			sampleHex: "ffe67b6abcdb4298b485dd04de806071", wantMask: "94a0c95e80"},
	} {
		initSecret := hkdfExtractSHA256(tc.salt, dcid)
		if got := hex.EncodeToString(initSecret); got != tc.wantInit {
			t.Errorf("%s initial_secret = %s, want %s", tc.name, got, tc.wantInit)
		}
		clientSecret := quicExpandLabel(initSecret, "client in", 32)
		if got := hex.EncodeToString(quicExpandLabel(clientSecret, tc.keyLabel, 16)); got != tc.wantKey {
			t.Errorf("%s key = %s, want %s", tc.name, got, tc.wantKey)
		}
		if got := hex.EncodeToString(quicExpandLabel(clientSecret, tc.ivLabel, 12)); got != tc.wantIV {
			t.Errorf("%s iv = %s, want %s", tc.name, got, tc.wantIV)
		}
		hpKey := quicExpandLabel(clientSecret, tc.hpLabel, 16)
		if got := hex.EncodeToString(hpKey); got != tc.wantHP {
			t.Errorf("%s hp = %s, want %s", tc.name, got, tc.wantHP)
		}
		sample, _ := hex.DecodeString(tc.sampleHex)
		block, err := aes.NewCipher(hpKey)
		if err != nil {
			t.Fatal(err)
		}
		var mask [16]byte
		block.Encrypt(mask[:], sample)
		if got := hex.EncodeToString(mask[:5]); got != tc.wantMask {
			t.Errorf("%s hp mask = %s, want %s", tc.name, got, tc.wantMask)
		}
	}
}
