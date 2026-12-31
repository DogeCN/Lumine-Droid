package masque

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"time"
)

// requestTimeout bounds a whole Cloudflare API call (connect,
// request and response body); the default client has none.
const requestTimeout = 30 * time.Second

var apiClient = &http.Client{Timeout: requestTimeout}

// --- wire types (subset of the registration API we use) ---

type apiRegistration struct {
	Key       string `json:"key"`
	InstallID string `json:"install_id"`
	FcmToken  string `json:"fcm_token"`
	Tos       string `json:"tos"`
	Model     string `json:"model"`
	Serial    string `json:"serial_number"`
	OsVersion string `json:"os_version"`
	KeyType   string `json:"key_type"`
	TunType   string `json:"tunnel_type"`
	Locale    string `json:"locale"`
}

type apiDeviceUpdate struct {
	Key     string `json:"key"`
	KeyType string `json:"key_type"`
	TunType string `json:"tunnel_type"`
	Name    string `json:"name,omitempty"`
}

type apiAccountData struct {
	ID     string `json:"id"`
	Token  string `json:"token,omitempty"`
	Config struct {
		Peers []struct {
			PublicKey string `json:"public_key"`
			Endpoint  struct {
				V4 string `json:"v4"`
				V6 string `json:"v6"`
			} `json:"endpoint"`
		} `json:"peers"`
		Interface struct {
			Addresses struct {
				V4 string `json:"v4"`
				V6 string `json:"v6"`
			} `json:"addresses"`
		} `json:"interface"`
	} `json:"config"`
}

type apiError struct {
	Success bool `json:"success"`
	Errors  []struct {
		Code    int    `json:"code"`
		Message string `json:"message"`
	} `json:"errors"`
}

func (e *apiError) Error() string {
	msg := "API errors:"
	for _, err := range e.Errors {
		msg += fmt.Sprintf(" [%d] %s;", err.Code, err.Message)
	}
	return msg
}

func apiDo(ctx context.Context, method, url string, body []byte, bearer string) ([]byte, error) {
	req, err := http.NewRequestWithContext(ctx, method, url, bytes.NewReader(body))
	if err != nil {
		return nil, err
	}
	for k, v := range apiHeaders {
		req.Header.Set(k, v)
	}
	if bearer != "" {
		req.Header.Set("Authorization", "Bearer "+bearer)
	}
	resp, err := apiClient.Do(req)
	if err != nil {
		return nil, err
	}
	defer func() { _ = resp.Body.Close() }()
	data, err := io.ReadAll(resp.Body)
	if err != nil {
		return nil, err
	}
	if resp.StatusCode != http.StatusOK {
		var apiErr apiError
		if jsonErr := json.Unmarshal(data, &apiErr); jsonErr == nil && len(apiErr.Errors) > 0 {
			return nil, &apiErr
		}
		return nil, fmt.Errorf("HTTP %s: %s", resp.Status, string(data))
	}
	return data, nil
}

// apiRegister creates a new account/device. The WireGuard key it
// registers is random and discarded; it only mimics the official
// Android client's first-boot exchange. The MASQUE device key is
// enrolled separately via apiEnrollKey.
func apiRegister(ctx context.Context, model, locale string) (*apiAccountData, error) {
	wgKey, err := generateRandomWgPubkey()
	if err != nil {
		return nil, err
	}
	serial, err := generateRandomAndroidSerial()
	if err != nil {
		return nil, err
	}
	payload, err := json.Marshal(apiRegistration{
		Key:     wgKey,
		Tos:     timeAsCfString(time.Now()),
		Model:   model,
		Serial:  serial,
		KeyType: keyTypeWg,
		TunType: tunTypeWg,
		Locale:  locale,
	})
	if err != nil {
		return nil, err
	}
	data, err := apiDo(ctx, http.MethodPost, apiURL+"/"+apiVersion+"/reg", payload, "")
	if err != nil {
		return nil, err
	}
	var account apiAccountData
	if err := json.Unmarshal(data, &account); err != nil {
		return nil, fmt.Errorf("decode register response: %w", err)
	}
	return &account, nil
}

// apiEnrollKey enrolls a MASQUE (secp256r1) device key on the freshly
// registered device and returns the updated account data including
// tunnel interface addresses and the endpoint public key.
func apiEnrollKey(ctx context.Context, deviceID, token string, pubKeyDER []byte, deviceName string) (*apiAccountData, error) {
	payload, err := json.Marshal(apiDeviceUpdate{
		Key:     base64.StdEncoding.EncodeToString(pubKeyDER),
		KeyType: keyTypeMasque,
		TunType: tunTypeMasque,
		Name:    deviceName,
	})
	if err != nil {
		return nil, err
	}
	data, err := apiDo(ctx, http.MethodPatch, apiURL+"/"+apiVersion+"/reg/"+deviceID, payload, token)
	if err != nil {
		return nil, err
	}
	var account apiAccountData
	if err := json.Unmarshal(data, &account); err != nil {
		return nil, fmt.Errorf("decode enroll response: %w", err)
	}
	return &account, nil
}
