package roverclient

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"sync/atomic"
	"testing"
	"time"
)

func TestClientRegisterDiscoverEtagAndHeartbeat(t *testing.T) {
	var discoverCalls atomic.Int32
	var heartbeats atomic.Int32
	const etag = `"epoch-1:1:v1:true"`

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("Authorization") != "Bearer secret" {
			http.Error(w, "unauthorized", http.StatusUnauthorized)
			return
		}
		switch r.URL.Path {
		case "/v1/client/instances/register":
			w.WriteHeader(http.StatusOK)
			_, _ = w.Write([]byte(`{"code":"OK","revision":1}`))
		case "/v1/client/instances/heartbeat":
			heartbeats.Add(1)
			w.WriteHeader(http.StatusOK)
			_, _ = w.Write([]byte(`{"code":"OK","revision":1}`))
		case "/v1/client/instances/unregister":
			w.WriteHeader(http.StatusOK)
			_, _ = w.Write([]byte(`{"code":"OK","revision":2}`))
		case "/v1/client/instances":
			discoverCalls.Add(1)
			if r.Header.Get("If-None-Match") == etag {
				w.Header().Set("ETag", etag)
				w.WriteHeader(http.StatusNotModified)
				return
			}
			w.Header().Set("ETag", etag)
			_ = json.NewEncoder(w).Encode(DiscoverResponse{
				Code:     "OK",
				Revision: 1,
				Epoch:    "epoch-1",
				Instances: []Instance{{
					ServiceName: "orders", InstanceID: "o-1", Host: "10.0.0.1", Port: 9001, Group: "v1", Healthy: true,
				}},
			})
		default:
			http.NotFound(w, r)
		}
	}))
	defer srv.Close()

	c := New(srv.URL, "secret")
	ctx := context.Background()
	if err := c.Register(ctx, RegisterInput{ServiceName: "orders", Host: "10.0.0.1", Port: 9001, Group: "v1"}); err != nil {
		t.Fatalf("Register failed: %v", err)
	}
	first, err := c.Discover(ctx, "orders", "v1", true)
	if err != nil || len(first.Instances) != 1 {
		t.Fatalf("First Discover failed: %v %+v", err, first)
	}
	second, err := c.Discover(ctx, "orders", "v1", true)
	if err != nil || len(second.Instances) != 1 || second.Revision != 1 {
		t.Fatalf("Cached 304 Discover failed: %v %+v", err, second)
	}
	if discoverCalls.Load() != 2 {
		t.Fatalf("expected 2 discover HTTP calls, got %d", discoverCalls.Load())
	}

	stop := c.StartHeartbeat(ctx, "orders", "orders-10.0.0.1:9001", 500*time.Millisecond)
	time.Sleep(650 * time.Millisecond)
	stop()
	if heartbeats.Load() < 1 {
		t.Fatalf("expected at least 1 heartbeat, got %d", heartbeats.Load())
	}
	if err := c.Unregister(ctx, "orders", "orders-10.0.0.1:9001"); err != nil {
		t.Fatalf("Unregister failed: %v", err)
	}
}
