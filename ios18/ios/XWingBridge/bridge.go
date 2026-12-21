package main

// #include <stdint.h>
import "C"

import (
	"bytes"
	"errors"
	"unsafe"

	"github.com/tink-crypto/tink-go/v2/hybrid"
	"github.com/tink-crypto/tink-go/v2/hybrid/hpke"
	"github.com/tink-crypto/tink-go/v2/insecurecleartextkeyset"
	"github.com/tink-crypto/tink-go/v2/keyset"
)

const maxKey = 4096
const maxPayload = 30 * 1024 * 1024

var requiredParameters = func() *hpke.Parameters {
	p, err := hpke.NewParameters(hpke.ParametersOpts{
		KEMID: hpke.X_WING, KDFID: hpke.HKDFSHA256, AEADID: hpke.AES128GCM, Variant: hpke.VariantNoPrefix,
	})
	if err != nil {
		panic(err)
	}
	return p
}()

func generate() ([]byte, error) {
	manager := keyset.NewManager()
	id, err := manager.AddNewKeyFromParameters(requiredParameters)
	if err != nil {
		return nil, err
	}
	if err := manager.SetPrimary(id); err != nil {
		return nil, err
	}
	handle, err := manager.Handle()
	if err != nil {
		return nil, err
	}
	var out bytes.Buffer
	err = insecurecleartextkeyset.Write(handle, keyset.NewBinaryWriter(&out))
	return out.Bytes(), err
}

func load(encoded []byte, public bool) (*keyset.Handle, error) {
	if len(encoded) == 0 || len(encoded) > maxKey {
		return nil, errors.New("invalid keyset size")
	}
	reader := keyset.NewBinaryReader(bytes.NewReader(encoded))
	var handle *keyset.Handle
	var err error
	if public {
		handle, err = keyset.ReadWithNoSecrets(reader)
	} else {
		handle, err = insecurecleartextkeyset.Read(reader)
	}
	if err != nil {
		return nil, err
	}
	primary, err := handle.Primary()
	if err != nil || handle.Len() != 1 || !requiredParameters.Equal(primary.Key().Parameters()) {
		return nil, errors.New("unexpected HPKE suite")
	}
	return handle, nil
}

func exportPublic(secret []byte) ([]byte, error) {
	handle, err := load(secret, false)
	if err != nil {
		return nil, err
	}
	public, err := handle.Public()
	if err != nil {
		return nil, err
	}
	var out bytes.Buffer
	err = public.WriteWithNoSecrets(keyset.NewBinaryWriter(&out))
	return out.Bytes(), err
}

// input is read only during the call. Go never retains a pointer provided by Swift.
func input(ptr *C.uint8_t, size C.int, maximum int) ([]byte, bool) {
	if size < 0 || int(size) > maximum || (ptr == nil && size != 0) {
		return nil, false
	}
	return unsafe.Slice((*byte)(unsafe.Pointer(ptr)), int(size)), true
}

func output(value []byte, err error, ptr *C.uint8_t, capacity C.int) C.int {
	if err != nil || capacity < 0 || len(value) > int(capacity) || (ptr == nil && len(value) != 0) {
		return -1
	}
	copy(unsafe.Slice((*byte)(unsafe.Pointer(ptr)), len(value)), value)
	return C.int(len(value))
}

//export submarine_xwing_generate
func submarine_xwing_generate(out *C.uint8_t, capacity C.int) C.int {
	secret, err := generate()
	defer clear(secret)
	return output(secret, err, out, capacity)
}

//export submarine_xwing_public
func submarine_xwing_public(key *C.uint8_t, keySize C.int, out *C.uint8_t, capacity C.int) C.int {
	secret, ok := input(key, keySize, maxKey)
	if !ok {
		return -1
	}
	public, err := exportPublic(secret)
	return output(public, err, out, capacity)
}

//export submarine_xwing_check
func submarine_xwing_check(key *C.uint8_t, keySize C.int) C.int {
	encoded, ok := input(key, keySize, maxKey)
	if !ok {
		return -1
	}
	if _, err := load(encoded, true); err != nil {
		return -1
	}
	return 0
}

//export submarine_xwing_crypt
func submarine_xwing_crypt(encrypt C.int, key *C.uint8_t, keySize C.int, context *C.uint8_t, contextSize C.int,
	payload *C.uint8_t, payloadSize C.int, out *C.uint8_t, capacity C.int) C.int {
	encoded, ok := input(key, keySize, maxKey)
	if !ok {
		return -1
	}
	info, ok := input(context, contextSize, 4096)
	if !ok {
		return -1
	}
	contents, ok := input(payload, payloadSize, maxPayload)
	if !ok {
		return -1
	}
	handle, err := load(encoded, encrypt != 0)
	if err != nil {
		return -1
	}
	if encrypt != 0 {
		primitive, err := hybrid.NewHybridEncrypt(handle)
		if err != nil {
			return -1
		}
		ciphertext, err := primitive.Encrypt(contents, info)
		return output(ciphertext, err, out, capacity)
	}
	primitive, err := hybrid.NewHybridDecrypt(handle)
	if err != nil {
		return -1
	}
	plain, err := primitive.Decrypt(contents, info)
	defer clear(plain)
	return output(plain, err, out, capacity)
}

func main() {}
