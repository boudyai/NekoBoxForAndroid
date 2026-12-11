package libcore

import (
	"crypto/x509"
	"encoding/pem"
	"log"
	"sync"
)

var (
	customCACertsMu  sync.RWMutex
	customCACertPEMs []string
	customCARawPEM   []byte
)

// updateRootCACerts loads optional PEM certificates from app-private storage
// without mutating unexported Go stdlib globals via go:linkname.
func updateRootCACerts(pemBytes []byte) {
	var parsed []string
	rest := pemBytes
	for len(rest) > 0 {
		var block *pem.Block
		block, rest = pem.Decode(rest)
		if block == nil {
			break
		}
		if block.Type == "CERTIFICATE" {
			parsed = append(parsed, string(pem.EncodeToMemory(block)))
		}
	}
	if len(parsed) == 0 {
		log.Println("failed to parse certificates from private ca.pem")
		return
	}

	rawCopy := append([]byte(nil), pemBytes...)
	customCACertsMu.Lock()
	customCACertPEMs = parsed
	customCARawPEM = rawCopy
	customCACertsMu.Unlock()
	log.Printf("private ca.pem loaded (%d certificate(s))", len(parsed))
}

func getCustomCACerts() []string {
	customCACertsMu.RLock()
	defer customCACertsMu.RUnlock()
	if len(customCACertPEMs) == 0 {
		return nil
	}
	out := make([]string, len(customCACertPEMs))
	copy(out, customCACertPEMs)
	return out
}

func customRootCAsPool() *x509.CertPool {
	customCACertsMu.RLock()
	raw := customCARawPEM
	customCACertsMu.RUnlock()
	if len(raw) == 0 {
		return nil
	}
	pool, err := x509.SystemCertPool()
	if err != nil || pool == nil {
		pool = x509.NewCertPool()
	}
	pool.AppendCertsFromPEM(raw)
	return pool
}
