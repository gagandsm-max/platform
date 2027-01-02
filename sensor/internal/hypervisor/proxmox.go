package hypervisor

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"maps"
	"net"
	"net/http"
	"net/url"
	"slices"
	"strconv"
	"strings"

	"platform/sensor/internal/coreclient"
)

const maxProxmoxBody = 16 << 20

type proxmoxResource struct {
	ID       string  `json:"id"`
	Type     string  `json:"type"`
	Node     string  `json:"node"`
	Name     string  `json:"name"`
	Storage  string  `json:"storage"`
	Status   string  `json:"status"`
	CPU      float64 `json:"cpu"`
	Mem      float64 `json:"mem"`
	MaxMem   float64 `json:"maxmem"`
	Disk     int64   `json:"disk"`
	MaxDisk  int64   `json:"maxdisk"`
	Shared   int     `json:"shared"`
	Template int     `json:"template"`
}

// collectProxmox reads a Proxmox VE cluster or node. A username holding "!" is an API token ID
// (user@realm!token) whose secret is the token; otherwise it is a user@realm password login.
func collectProxmox(ctx context.Context, task coreclient.HypervisorTask) ([]coreclient.HypervisorObject, error) {
	base := "https://" + net.JoinHostPort(task.Address, strconv.Itoa(task.Port)) + "/api2/json"
	transport := &http.Transport{TLSClientConfig: pinnedTLS(task.TLSSHA256)}
	defer transport.CloseIdleConnections()
	client := &http.Client{
		Transport: transport,
		// The credential goes only to the recorded server.
		CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
	}
	call := func(req *http.Request, into any) error {
		response, err := client.Do(req)
		if err != nil {
			return err
		}
		defer response.Body.Close()
		if response.StatusCode == http.StatusUnauthorized {
			return ErrAuth
		}
		if response.StatusCode != http.StatusOK {
			return errors.New("unexpected status")
		}
		return json.NewDecoder(io.LimitReader(response.Body, maxProxmoxBody)).Decode(into)
	}

	header, value := "Authorization", "PVEAPIToken="+task.Username+"="+string(task.Secret)
	if !strings.Contains(task.Username, "!") {
		form := url.Values{"username": {task.Username}, "password": {string(task.Secret)}}
		req, err := http.NewRequestWithContext(ctx, http.MethodPost, base+"/access/ticket",
			strings.NewReader(form.Encode()))
		if err != nil {
			return nil, err
		}
		req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
		var login struct {
			Data struct {
				Ticket string `json:"ticket"`
			} `json:"data"`
		}
		if err := call(req, &login); err != nil {
			return nil, err
		}
		if login.Data.Ticket == "" {
			return nil, ErrAuth
		}
		header, value = "Cookie", "PVEAuthCookie="+login.Data.Ticket
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, base+"/cluster/resources", nil)
	if err != nil {
		return nil, err
	}
	req.Header.Set(header, value)
	var answer struct {
		Data []proxmoxResource `json:"data"`
	}
	if err := call(req, &answer); err != nil {
		return nil, err
	}
	return proxmoxObjects(answer.Data)
}

func proxmoxObjects(resources []proxmoxResource) ([]coreclient.HypervisorObject, error) {
	var objects []coreclient.HypervisorObject
	shared := map[string]proxmoxResource{}
	hosts := 0
	for _, r := range resources {
		switch r.Type {
		case "node":
			hosts++
			o := coreclient.HypervisorObject{Kind: "HOST", Ref: r.ID, Name: r.Node, State: "DISCONNECTED"}
			if r.Status == "online" {
				o.State = "CONNECTED"
				o.CPUPercent = percent(r.CPU, 1)
				o.MemoryPercent = percent(r.Mem, r.MaxMem)
			}
			objects = append(objects, o)
		case "qemu", "lxc":
			if r.Template != 0 {
				continue
			}
			o := coreclient.HypervisorObject{Kind: "VM", Ref: r.ID, Name: r.Name, Host: r.Node, State: "OFF"}
			switch r.Status {
			case "running":
				o.State = "ON"
				o.CPUPercent = percent(r.CPU, 1)
				o.MemoryPercent = percent(r.Mem, r.MaxMem)
			case "paused", "suspended":
				o.State = "SUSPENDED"
			}
			objects = append(objects, o)
		case "storage":
			if r.Shared == 0 {
				objects = append(objects, proxmoxStorage(r, r.ID, r.Node))
				continue
			}
			// Shared storage is listed once for every node that mounts it; any node that reaches it counts.
			if seen, ok := shared[r.Storage]; !ok || seen.Status != "available" {
				shared[r.Storage] = r
			}
		}
	}
	for _, name := range slices.Sorted(maps.Keys(shared)) {
		objects = append(objects, proxmoxStorage(shared[name], "storage/"+name, ""))
	}
	// An account without permissions gets an empty list, which must not look like an empty cluster.
	if hosts == 0 {
		return nil, errors.New("no nodes visible")
	}
	return objects, nil
}

func proxmoxStorage(r proxmoxResource, ref, host string) coreclient.HypervisorObject {
	o := coreclient.HypervisorObject{Kind: "DATASTORE", Ref: ref, Name: r.Storage, Host: host, State: "INACCESSIBLE"}
	if r.Status == "available" {
		o.State = "ACCESSIBLE"
		if r.MaxDisk > 0 {
			total, used := r.MaxDisk, max(0, min(r.Disk, r.MaxDisk))
			o.CapacityBytes, o.UsedBytes = &total, &used
		}
	}
	return o
}
