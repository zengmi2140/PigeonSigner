// Run from the verified keycard-go module (see README.md). All keys are public
// fixtures. Cryptographic expected values come from the pinned SDK and its
// go-ethereum dependency, not the Rust implementation.
package main

import (
	"crypto/sha256"
	"encoding/asn1"
	"encoding/hex"
	"encoding/json"
	"math/big"
	"os"

	eth "github.com/ethereum/go-ethereum/crypto"
	keycard "github.com/keycard-tech/keycard-go/v4"
	"github.com/keycard-tech/keycard-go/v4/apdu"
	kc "github.com/keycard-tech/keycard-go/v4/crypto"
	"github.com/keycard-tech/keycard-go/v4/globalplatform"
)

func must[T any](v T, err error) T {
	if err != nil {
		panic(err)
	}
	return v
}

func main() {
	out := map[string]string{"sdk_commit": "b08c0f5f516e03c15671038426f3c700504454ba"}
	put := func(name string, value []byte) { out[name] = hex.EncodeToString(value) }
	scalar := func(n byte) []byte {
		b := make([]byte, 32)
		b[31] = n
		return b
	}
	host := must(eth.ToECDSA(scalar(3)))
	card := must(eth.ToECDSA(scalar(4)))
	identity := must(eth.ToECDSA(scalar(5)))
	ca := must(eth.ToECDSA(scalar(6)))
	identityPub := eth.CompressPubkey(&identity.PublicKey)
	caDigest := sha256.Sum256(identityPub)
	put("certificate", append(identityPub, must(eth.Sign(caDigest[:], ca))...))
	put("ca_public_key", eth.CompressPubkey(&ca.PublicKey))

	salt := make([]byte, 32)
	for i := range salt {
		salt[i] = byte(i)
	}
	label := []byte("sc_v2_ccm")
	hostPub := eth.FromECDSAPub(&host.PublicKey)
	cardPub := eth.FromECDSAPub(&card.PublicKey)
	transcript := sha256.Sum256(append(append(append([]byte{}, label...), salt...), append(hostPub, cardPub...)...))
	signature := must(eth.Sign(transcript[:], identity))
	r, s := new(big.Int).SetBytes(signature[:32]), new(big.Int).SetBytes(signature[32:64])
	der := func(s *big.Int) []byte { return must(asn1.Marshal(struct{ R, S *big.Int }{r, s})) }
	put("salt", salt)
	put("host_private_key", scalar(3))
	put("transcript_sha256", transcript[:])
	put("handshake_request", must(apdu.NewCommand(globalplatform.ClaGp, keycard.InsOpenSecureChannel, 0, 0, append(salt, hostPub...)).Serialize()))
	put("handshake_response", append(append(cardPub, der(s)...), 0x90, 0))
	highS := new(big.Int).Sub(eth.S256().Params().N, s)
	put("handshake_high_s_response", append(append(cardPub, der(highS)...), 0x90, 0))

	shared := kc.GenerateECDHSharedSecret(host, &card.PublicKey)
	okm := must(kc.HKDFDerive(label, salt, shared, 32))
	put("host_to_card", okm[:16])
	put("card_to_host", okm[16:])
	inner := []byte{globalplatform.ClaGp, keycard.InsGetStatus, 0, 0, 0}
	status := []byte{0xA3, 9, 2, 1, 3, 2, 1, 5, 1, 1, 0xFF, 0x90, 0}
	put("status_plaintext", status[:len(status)-2])
	for i, name := range []string{"first", "second", "last"} {
		nonce := make([]byte, 13)
		nonce[12] = byte(i)
		if name == "last" {
			for j := range nonce {
				nonce[j] = 0xFF
			}
			nonce[12]--
		}
		command := must(kc.AESCCMEncrypt(okm[:16], nonce, inner))
		put(name+"_request", must(apdu.NewCommand(globalplatform.ClaGp, keycard.InsSecuredAPDU, 0, 0, command).Serialize()))
		put(name+"_response", append(must(kc.AESCCMEncrypt(okm[16:], nonce, status)), 0x90, 0))
	}
	nonce := make([]byte, 13)
	put("inner_rejection", append(must(kc.AESCCMEncrypt(okm[16:], nonce, []byte{0x6A, 0x86})), 0x90, 0))
	put("short_inner_response", append(must(kc.AESCCMEncrypt(okm[16:], nonce, []byte{0x90})), 0x90, 0))
	encoder := json.NewEncoder(os.Stdout)
	encoder.SetIndent("", "  ")
	if err := encoder.Encode(out); err != nil {
		panic(err)
	}
}
