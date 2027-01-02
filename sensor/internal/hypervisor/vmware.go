package hypervisor

import (
	"context"
	"crypto/tls"
	"net"
	"net/url"
	"strconv"
	"strings"
	"time"

	"github.com/vmware/govmomi/session"
	"github.com/vmware/govmomi/view"
	"github.com/vmware/govmomi/vim25"
	"github.com/vmware/govmomi/vim25/mo"
	"github.com/vmware/govmomi/vim25/soap"
	"github.com/vmware/govmomi/vim25/types"

	"platform/sensor/internal/coreclient"
)

// collectVMware reads a vCenter server or a single ESXi host.
func collectVMware(ctx context.Context, task coreclient.HypervisorTask, tlsConfig *tls.Config) ([]coreclient.HypervisorObject, error) {
	endpoint := &url.URL{Scheme: "https", Host: net.JoinHostPort(task.Address, strconv.Itoa(task.Port)), Path: "/sdk"}
	transport := soap.NewClient(endpoint, true)
	transport.DefaultTransport().TLSClientConfig = tlsConfig
	client, err := vim25.NewClient(ctx, transport)
	if err != nil {
		return nil, err
	}
	sessions := session.NewManager(client)
	if err := sessions.Login(ctx, url.UserPassword(task.Username, string(task.Secret))); err != nil {
		if soap.IsSoapFault(err) {
			if _, ok := soap.ToSoapFault(err).VimFault().(types.InvalidLogin); ok {
				return nil, ErrAuth
			}
		}
		return nil, err
	}
	defer func() {
		// Management servers limit sessions, so log out even when the read ran out of time.
		logout, cancel := context.WithTimeout(context.WithoutCancel(ctx), 10*time.Second)
		defer cancel()
		_ = sessions.Logout(logout)
	}()

	var hosts []mo.HostSystem
	var machines []mo.VirtualMachine
	var stores []mo.Datastore
	views := view.NewManager(client)
	retrieve := func(kind string, properties []string, into any) error {
		container, err := views.CreateContainerView(ctx, client.ServiceContent.RootFolder, []string{kind}, true)
		if err != nil {
			return err
		}
		defer func() { _ = container.Destroy(context.WithoutCancel(ctx)) }()
		return container.Retrieve(ctx, []string{kind}, properties, into)
	}
	if err := retrieve("HostSystem", []string{"summary"}, &hosts); err != nil {
		return nil, err
	}
	if err := retrieve("VirtualMachine", []string{"summary"}, &machines); err != nil {
		return nil, err
	}
	if err := retrieve("Datastore", []string{"summary"}, &stores); err != nil {
		return nil, err
	}

	objects := make([]coreclient.HypervisorObject, 0, len(hosts)+len(machines)+len(stores))
	hostNames := map[string]string{}
	for _, h := range hosts {
		summary := h.Summary
		object := coreclient.HypervisorObject{Kind: "HOST", Ref: h.Self.Value, Name: summary.Config.Name}
		hostNames[h.Self.Value] = summary.Config.Name
		if summary.Runtime != nil {
			object.State = string(summary.Runtime.ConnectionState)
		}
		if hw := summary.Hardware; hw != nil && object.State == string(types.HostSystemConnectionStateConnected) {
			object.CPUPercent = percent(float64(summary.QuickStats.OverallCpuUsage), float64(hw.CpuMhz)*float64(hw.NumCpuCores))
			object.MemoryPercent = percent(float64(summary.QuickStats.OverallMemoryUsage)*(1<<20), float64(hw.MemorySize))
		}
		objects = append(objects, object)
	}
	for _, m := range machines {
		summary := m.Summary
		if summary.Config.Template {
			continue
		}
		object := coreclient.HypervisorObject{Kind: "VM", Ref: m.Self.Value, Name: summary.Config.Name,
			State: strings.TrimPrefix(string(summary.Runtime.PowerState), "powered")}
		if summary.Runtime.Host != nil {
			object.Host = hostNames[summary.Runtime.Host.Value]
		}
		if summary.Runtime.PowerState == types.VirtualMachinePowerStatePoweredOn {
			object.CPUPercent = percent(float64(summary.QuickStats.OverallCpuUsage), float64(summary.Runtime.MaxCpuUsage))
			object.MemoryPercent = percent(float64(summary.QuickStats.GuestMemoryUsage), float64(summary.Config.MemorySizeMB))
		}
		objects = append(objects, object)
	}
	for _, d := range stores {
		summary := d.Summary
		object := coreclient.HypervisorObject{Kind: "DATASTORE", Ref: d.Self.Value, Name: summary.Name, State: "accessible"}
		if !summary.Accessible {
			object.State = "inaccessible"
		} else if summary.Capacity > 0 {
			used := max(0, summary.Capacity-summary.FreeSpace)
			object.CapacityBytes, object.UsedBytes = &summary.Capacity, &used
		}
		objects = append(objects, object)
	}
	// "poweredOn" became "On"; keep one spelling for every platform.
	for i := range objects {
		objects[i].State = strings.ToUpper(objects[i].State)
	}
	return objects, nil
}

// percent is nil when the platform did not give a usable total.
func percent(used, total float64) *float64 {
	if total <= 0 {
		return nil
	}
	value := min(100, max(0, 100*used/total))
	return &value
}
