package core

import (
	"crypto/aes"
	"crypto/cipher"
	"crypto/hmac"
	"crypto/sha256"
	"encoding/binary"
)

// QUIC Initial SNI extraction for domain-based routing of QUIC (HTTP/3)
// flows. Without it, UDP flows can only be routed by IP, so domain rules
// (NAT64 egress, per-domain mode) silently miss QUIC traffic: e.g. a
// browser that upgrades to HTTP/3 via Alt-Svc loses its NAT64 egress and
// the target site sees the direct egress IP (Cloudflare block page).
// This mirrors the "sniff, then route" step Xray/v2rayNG perform for
// QUIC: decrypt the Initial packets with the public initial secrets
// (RFC 9001 §5.2), reassemble the CRYPTO stream, and read the TLS SNI.

const (
	quicVersion1 = 0x00000001
	quicVersion2 = 0x6b3343cf
)

var (
	quicV1InitialSalt = []byte{
		0x38, 0x76, 0x2c, 0xf7, 0xf5, 0x59, 0x34, 0xb3,
		0x4d, 0x17, 0x9a, 0xe6, 0xa4, 0xc8, 0x0c, 0xad,
		0xcc, 0xbb, 0x7f, 0x0a,
	}
	// RFC 9369 §3.3.1 QUIC v2 initial salt (verified against the RFC
	// text). If decryption ever disagrees with a client stack it
	// simply fails and sniffing degrades to IP-only routing (the
	// pre-sniffing behavior), never a hard error.
	quicV2InitialSalt = []byte{
		0x0d, 0xed, 0xe3, 0xde, 0xf7, 0x00, 0xa6, 0xdb,
		0x81, 0x93, 0x81, 0xbe, 0x6e, 0x26, 0x9d, 0xcb,
		0xf9, 0xbd, 0x2e, 0xd9,
	}
)

func hkdfExtractSHA256(salt, ikm []byte) []byte {
	h := hmac.New(sha256.New, salt)
	h.Write(ikm)
	return h.Sum(nil)
}

func hkdfExpandSHA256(prk, info []byte, length int) []byte {
	var out, t []byte
	for counter := byte(1); len(out) < length; counter++ {
		h := hmac.New(sha256.New, prk)
		h.Write(t)
		h.Write(info)
		h.Write([]byte{counter})
		t = h.Sum(nil)
		out = append(out, t...)
	}
	return out[:length]
}

func quicExpandLabel(secret []byte, label string, length int) []byte {
	fullLabel := "tls13 " + label
	info := make([]byte, 0, 2+1+len(fullLabel)+1)
	info = binary.BigEndian.AppendUint16(info, uint16(length))
	info = append(info, byte(len(fullLabel)))
	info = append(info, fullLabel...)
	info = append(info, 0) // empty context
	return hkdfExpandSHA256(secret, info, length)
}

func quicVarint(b []byte) (uint64, int, bool) {
	if len(b) == 0 {
		return 0, 0, false
	}
	n := 1 << (b[0] >> 6)
	if len(b) < n {
		return 0, 0, false
	}
	v := uint64(b[0] & 0x3f)
	for i := 1; i < n; i++ {
		v = v<<8 | uint64(b[i])
	}
	return v, n, true
}

type quicInitialHeader struct {
	version  uint32
	dcid     []byte
	pnOffset int
	length   int
}

func parseQUICInitialHeader(pkt []byte) (quicInitialHeader, bool) {
	var h quicInitialHeader
	if len(pkt) < 6 || pkt[0]&0x80 == 0 {
		return h, false
	}
	h.version = binary.BigEndian.Uint32(pkt[1:5])
	if h.version == 0 {
		return h, false // version negotiation packet, not an Initial
	}
	// Reject other long-header packet types (Handshake, 0-RTT, Retry):
	// v1 Initial type bits are 00, v2 Initial type bits are 01
	// (RFC 9369 §3.2). The type bits are not header-protected.
	switch h.version {
	case quicVersion1:
		if pkt[0]>>4&0x03 != 0x00 {
			return h, false
		}
	case quicVersion2:
		if pkt[0]>>4&0x03 != 0x01 {
			return h, false
		}
	}
	pos := 5
	dcidLen := int(pkt[pos])
	pos++
	if pos+dcidLen > len(pkt) {
		return h, false
	}
	h.dcid = pkt[pos : pos+dcidLen]
	pos += dcidLen
	if pos >= len(pkt) {
		return h, false
	}
	scidLen := int(pkt[pos])
	pos++
	if pos+scidLen > len(pkt) {
		return h, false
	}
	pos += scidLen
	tokenLen, n, ok := quicVarint(pkt[pos:])
	if !ok || tokenLen > uint64(len(pkt)) {
		return h, false
	}
	pos += n + int(tokenLen)
	if pos > len(pkt) {
		return h, false
	}
	length, n, ok := quicVarint(pkt[pos:])
	if !ok {
		return h, false
	}
	pos += n
	h.length = int(length)
	h.pnOffset = pos
	return h, true
}

func quicInitialSalt(version uint32) ([]byte, bool) {
	switch version {
	case quicVersion1:
		return quicV1InitialSalt, true
	case quicVersion2:
		return quicV2InitialSalt, true
	}
	return nil, false
}

// LooksLikeQUICInitial reports whether b starts a QUIC v1/v2 Initial
// packet long enough to sample for header protection.
func LooksLikeQUICInitial(b []byte) bool {
	h, ok := parseQUICInitialHeader(b)
	if !ok {
		return false
	}
	if _, ok := quicInitialSalt(h.version); !ok {
		return false
	}
	return len(b) >= h.pnOffset+20
}

func decryptQUICInitial(pkt []byte, h quicInitialHeader) ([]byte, bool) {
	salt, ok := quicInitialSalt(h.version)
	if !ok {
		return nil, false
	}
	end := h.pnOffset + h.length
	if h.length <= 0 || end > len(pkt) {
		end = len(pkt)
	}
	// Need the packet-number field plus a 16-byte sample at pnOffset+4.
	if h.pnOffset+20 > end || h.pnOffset+1 > end {
		return nil, false
	}

	initialSecret := hkdfExtractSHA256(salt, h.dcid)
	clientSecret := quicExpandLabel(initialSecret, "client in", 32)
	keyLabel, ivLabel, hpLabel := "quic key", "quic iv", "quic hp"
	if h.version == quicVersion2 {
		// RFC 9369 §3.3.2: v2 uses "quicv2 ..." HKDF labels.
		keyLabel, ivLabel, hpLabel = "quicv2 key", "quicv2 iv", "quicv2 hp"
	}
	key := quicExpandLabel(clientSecret, keyLabel, 16)
	iv := quicExpandLabel(clientSecret, ivLabel, 12)
	hpKey := quicExpandLabel(clientSecret, hpLabel, 16)

	hpBlock, err := aes.NewCipher(hpKey)
	if err != nil {
		return nil, false
	}
	var mask [16]byte
	hpBlock.Encrypt(mask[:], pkt[h.pnOffset+4:h.pnOffset+20])

	first := pkt[0] ^ (mask[0] & 0x0f)
	pnLen := int(first&0x03) + 1
	if h.pnOffset+pnLen > end {
		return nil, false
	}
	pnBytes := make([]byte, pnLen)
	var pn uint64
	for i := 0; i < pnLen; i++ {
		pnBytes[i] = pkt[h.pnOffset+i] ^ mask[1+i]
		pn = pn<<8 | uint64(pnBytes[i])
	}

	nonce := make([]byte, 12)
	copy(nonce, iv)
	var pnBE [12]byte
	binary.BigEndian.PutUint64(pnBE[4:], pn)
	for i := range nonce {
		nonce[i] ^= pnBE[i]
	}

	block, err := aes.NewCipher(key)
	if err != nil {
		return nil, false
	}
	gcm, err := cipher.NewGCM(block)
	if err != nil {
		return nil, false
	}
	aad := make([]byte, 0, h.pnOffset+pnLen)
	aad = append(aad, pkt[:h.pnOffset]...)
	aad[0] = first
	aad = append(aad, pnBytes...)

	plain, err := gcm.Open(nil, nonce, pkt[h.pnOffset+pnLen:end], aad)
	if err != nil {
		return nil, false
	}
	return plain, true
}

type cryptoSegment struct {
	offset uint64
	data   []byte
}

func skipQUICVarints(b []byte, count int) (int, bool) {
	pos := 0
	for i := 0; i < count; i++ {
		_, n, ok := quicVarint(b[pos:])
		if !ok {
			return 0, false
		}
		pos += n
	}
	return pos, true
}

// collectCryptoFrames walks QUIC frames in a decrypted Initial payload
// and appends CRYPTO stream segments. Unknown frame types abort the
// walk (already-collected segments stay usable).
func collectCryptoFrames(plain []byte, segments *[]cryptoSegment) {
	pos := 0
	for pos < len(plain) {
		frameType, n, ok := quicVarint(plain[pos:])
		if !ok {
			return
		}
		pos += n
		switch {
		case frameType == 0x00 || frameType == 0x01: // PADDING, PING
		case frameType == 0x02 || frameType == 0x03: // ACK / ACK_ECN
			skipped, ok := skipQUICVarints(plain[pos:], 2) // largest acknowledged, ACK delay
			if !ok {
				return
			}
			pos += skipped
			rangeCount, n, ok := quicVarint(plain[pos:])
			if !ok {
				return
			}
			pos += n
			skipped, ok = skipQUICVarints(plain[pos:], 1+int(rangeCount)*2) // first range + (gap, range) pairs
			if !ok {
				return
			}
			pos += skipped
			if frameType == 0x03 {
				skipped, ok = skipQUICVarints(plain[pos:], 3)
				if !ok {
					return
				}
				pos += skipped
			}
		case frameType == 0x06: // CRYPTO
			offset, n, ok := quicVarint(plain[pos:])
			if !ok {
				return
			}
			pos += n
			length, n, ok := quicVarint(plain[pos:])
			if !ok {
				return
			}
			pos += n
			if length > uint64(len(plain)-pos) {
				return
			}
			*segments = append(*segments, cryptoSegment{
				offset: offset,
				data:   append([]byte(nil), plain[pos:pos+int(length)]...),
			})
			pos += int(length)
		case frameType >= 0x08 && frameType <= 0x0f: // STREAM
			skipped, ok := skipQUICVarints(plain[pos:], 1) // stream id
			if !ok {
				return
			}
			pos += skipped
			if frameType&0x04 != 0 { // OFF bit: explicit offset varint
				_, n, ok := quicVarint(plain[pos:])
				if !ok {
					return
				}
				pos += n
			}
			if frameType&0x02 != 0 { // LEN bit: explicit length varint
				length, n, ok := quicVarint(plain[pos:])
				if !ok {
					return
				}
				pos += n
				if length > uint64(len(plain)-pos) {
					return
				}
				pos += int(length)
			} else {
				// No length field: data runs to the end of the packet.
				pos = len(plain)
			}
		default:
			return
		}
	}
}

const maxSniffStreamBytes = 64 * 1024

// ExtractQUICSNI reassembles the client's CRYPTO stream from the given
// QUIC Initial datagrams and returns the TLS SNI when a complete
// ClientHello record is available.
func ExtractQUICSNI(datagrams [][]byte) (string, bool) {
	var segments []cryptoSegment
	for _, d := range datagrams {
		h, ok := parseQUICInitialHeader(d)
		if !ok {
			continue
		}
		plain, ok := decryptQUICInitial(d, h)
		if !ok {
			continue
		}
		collectCryptoFrames(plain, &segments)
	}
	if len(segments) == 0 {
		return "", false
	}

	var maxEnd uint64
	for _, s := range segments {
		if end := s.offset + uint64(len(s.data)); end > maxEnd {
			maxEnd = end
		}
	}
	if maxEnd == 0 || maxEnd > maxSniffStreamBytes {
		return "", false
	}
	stream := make([]byte, int(maxEnd))
	for _, s := range segments {
		copy(stream[s.offset:], s.data)
	}
	// QUIC CRYPTO carries raw TLS handshake messages without record
	// framing. parseClientHello expects a TLS record, so wrap the
	// first handshake message in a synthetic record header (a stream
	// that already starts with a record header is passed through).
	record := stream
	if len(stream) < 4 {
		return "", false
	}
	switch stream[0] {
	case tlsHandshakeTypeClientHello:
		hsLen := int(stream[1])<<16 | int(stream[2])<<8 | int(stream[3])
		msgLen := 4 + hsLen
		if msgLen > len(stream) {
			return "", false // incomplete ClientHello
		}
		record = make([]byte, 0, tlsRecordHeaderLen+msgLen)
		record = append(record,
			tlsRecordTypeHandshake, 0x03, 0x01,
			byte(msgLen>>8), byte(msgLen))
		record = append(record, stream[:msgLen]...)
	case tlsRecordTypeHandshake:
		if len(stream) < tlsRecordHeaderLen {
			return "", false
		}
	default:
		return "", false
	}
	_, sniStart, sniLen, _, _, err := parseClientHello(record)
	if err != nil || sniStart < 0 || sniLen <= 0 || sniStart+sniLen > len(record) {
		return "", false
	}
	return string(record[sniStart : sniStart+sniLen]), true
}
