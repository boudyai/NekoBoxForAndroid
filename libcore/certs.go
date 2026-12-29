package libcore

import (
	"crypto/x509"
	"encoding/pem"
	"libcore/ech"
	"log"
	"os"
	"path/filepath"
	"sync"
)

var (
	customCACertsMu  sync.RWMutex
	customCACertPEMs []string
	customCARawPEM   []byte
	customCALoadOnce sync.Once
)

// ensureCustomCALoaded reads optional user ca.pem strictly from app-private internal storage
// at most once, guaranteeing availability before the first NewSingBoxInstance() call.
func ensureCustomCALoaded() {
	if internalAssetsPath == "" {
		return
	}
	customCALoadOnce.Do(func() {
		pemBytes, err := os.ReadFile(filepath.Join(internalAssetsPath, "ca.pem"))
		if err == nil {
			updateRootCACerts(pemBytes)
		}
	})
}

// updateRootCACerts loads optional PEM certificates from app-private storage
// without mutating unexported Go stdlib globals via go:linkname.
func updateRootCACerts(pemBytes []byte) {
	var parsed []string
	var validRaw []byte
	rest := pemBytes
	for len(rest) > 0 {
		var block *pem.Block
		block, rest = pem.Decode(rest)
		if block == nil {
			break
		}
		if block.Type == "CERTIFICATE" {
			if _, err := x509.ParseCertificate(block.Bytes); err != nil {
				log.Println("skipping invalid certificate in private ca.pem:", err)
				continue
			}
			encoded := pem.EncodeToMemory(block)
			parsed = append(parsed, string(encoded))
			validRaw = append(validRaw, encoded...)
		}
	}
	if len(parsed) == 0 {
		log.Println("failed to parse certificates from private ca.pem")
		return
	}

	customCACertsMu.Lock()
	customCACertPEMs = parsed
	customCARawPEM = validRaw
	customCACertsMu.Unlock()
	ech.SetRootCAs(customRootCAsPool())
	log.Printf("private ca.pem loaded (%d certificate(s))", len(parsed))
}

func getCustomCACerts() []string {
	ensureCustomCALoaded()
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
