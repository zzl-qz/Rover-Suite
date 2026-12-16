// Package roverclient provides a zero-dependency Go client for Rover Nameserver HTTP Client API (/v1/client/*).
package roverclient

import (
	"bytes"
	"context"
	"crypto/rand"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"time"
)

const maxResponseBytes = 4 << 20

type Instance struct {
	ServiceName string            `json:"serviceName"`
	InstanceID  string            `json:"instanceId"`
	Host        string            `json:"host"`
	Port        int               `json:"port"`
	Weight      int               `json:"weight"`
	Group       string            `json:"group,omitempty"`
	Zone        string            `json:"zone,omitempty"`
	Healthy     bool              `json:"healthy"`
	Metadata    map[string]string `json:"metadata,omitempty"`
}

type RegisterInput struct {
	ServiceName string            `json:"serviceName"`
	InstanceID  string            `json:"instanceId"`
	SessionID   string            `json:"sessionId"`
	Host        string            `json:"host"`
	Port        int               `json:"port"`
	Weight      int               `json:"weight"`
	Group       string            `json:"group,omitempty"`
	Zone        string            `json:"zone,omitempty"`
	Metadata    map[string]string `json:"metadata,omitempty"`
}

type DiscoverResponse struct {
	Code      string     `json:"code"`
	Revision  int64      `json:"revision"`
	Epoch     string     `json:"epoch"`
	Instances []Instance `json:"instances"`
}

type cachedDiscover struct {
	etag string
	resp *DiscoverResponse
}

type Client struct {
	BaseURL    string
	Token      string
	SessionID  string
	HTTPClient *http.Client

	mu        sync.Mutex
	etagCache map[string]cachedDiscover
}

func New(baseURL, token string) *Client {
	return &Client{
		BaseURL:    strings.TrimRight(baseURL, "/"),
		Token:      token,
		SessionID:  newUUIDv4(),
		HTTPClient: &http.Client{Timeout: 5 * time.Second},
		etagCache:  make(map[string]cachedDiscover),
	}
}

func (c *Client) Register(ctx context.Context, in RegisterInput) error {
	if in.SessionID == "" {
		in.SessionID = c.SessionID
	}
	if in.InstanceID == "" {
		in.InstanceID = fmt.Sprintf("%s-%s:%d", in.ServiceName, in.Host, in.Port)
	}
	if in.Weight <= 0 {
		in.Weight = 100
	}
	return c.post(ctx, "/v1/client/instances/register", in)
}

func (c *Client) Heartbeat(ctx context.Context, serviceName, instanceID string) error {
	return c.post(ctx, "/v1/client/instances/heartbeat", map[string]string{
		"serviceName": serviceName,
		"instanceId":  instanceID,
		"sessionId":   c.SessionID,
	})
}

// StartHeartbeat starts a background goroutine sending periodic heartbeats until stop() or ctx cancellation.
func (c *Client) StartHeartbeat(ctx context.Context, serviceName, instanceID string, interval time.Duration) func() {
	if interval < 500*time.Millisecond {
		interval = 500 * time.Millisecond
	}
	hbCtx, cancel := context.WithCancel(ctx)
	done := make(chan struct{})
	go func() {
		defer close(done)
		ticker := time.NewTicker(interval)
		defer ticker.Stop()
		for {
			select {
			case <-hbCtx.Done():
				return
			case <-ticker.C:
				_ = c.Heartbeat(hbCtx, serviceName, instanceID)
			}
		}
	}()
	return func() {
		cancel()
		<-done
	}
}

func (c *Client) Unregister(ctx context.Context, serviceName, instanceID string) error {
	return c.post(ctx, "/v1/client/instances/unregister", map[string]string{
		"serviceName": serviceName,
		"instanceId":  instanceID,
		"sessionId":   c.SessionID,
	})
}

func (c *Client) Discover(ctx context.Context, serviceName, group string, healthyOnly bool) (*DiscoverResponse, error) {
	q := url.Values{}
	q.Set("serviceName", serviceName)
	q.Set("healthyOnly", fmt.Sprintf("%t", healthyOnly))
	if group != "" {
		q.Set("group", group)
	}
	path := "/v1/client/instances?" + q.Encode()
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, c.BaseURL+path, nil)
	if err != nil {
		return nil, err
	}
	if c.Token != "" {
		req.Header.Set("Authorization", "Bearer "+c.Token)
	}
	c.mu.Lock()
	cached, hasCached := c.etagCache[path]
	c.mu.Unlock()
	if hasCached && cached.etag != "" {
		req.Header.Set("If-None-Match", cached.etag)
	}

	resp, err := c.HTTPClient.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode == http.StatusNotModified && hasCached {
		return cached.resp, nil
	}
	raw, err := io.ReadAll(io.LimitReader(resp.Body, maxResponseBytes))
	if err != nil {
		return nil, err
	}
	if resp.StatusCode >= 300 {
		return nil, fmt.Errorf("rover nameserver HTTP %d: %s", resp.StatusCode, string(raw))
	}
	var out DiscoverResponse
	if err := json.Unmarshal(raw, &out); err != nil {
		return nil, err
	}
	if etag := resp.Header.Get("ETag"); etag != "" {
		c.mu.Lock()
		if c.etagCache == nil {
			c.etagCache = make(map[string]cachedDiscover)
		}
		c.etagCache[path] = cachedDiscover{etag: etag, resp: &out}
		c.mu.Unlock()
	}
	return &out, nil
}

func (c *Client) post(ctx context.Context, path string, body any) error {
	raw, err := json.Marshal(body)
	if err != nil {
		return err
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, c.BaseURL+path, bytes.NewReader(raw))
	if err != nil {
		return err
	}
	req.Header.Set("Content-Type", "application/json; charset=utf-8")
	if c.Token != "" {
		req.Header.Set("Authorization", "Bearer "+c.Token)
	}
	resp, err := c.HTTPClient.Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	if resp.StatusCode >= 300 {
		msg, _ := io.ReadAll(io.LimitReader(resp.Body, maxResponseBytes))
		return fmt.Errorf("rover nameserver HTTP %d: %s", resp.StatusCode, string(msg))
	}
	return nil
}

func newUUIDv4() string {
	var b [16]byte
	_, _ = rand.Read(b[:])
	b[6] = (b[6] & 0x0f) | 0x40
	b[8] = (b[8] & 0x3f) | 0x80
	return fmt.Sprintf("%08x-%04x-%04x-%04x-%012x", b[0:4], b[4:6], b[6:8], b[8:10], b[10:16])
}
