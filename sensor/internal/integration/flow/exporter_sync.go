package flowintegration

import (
	"context"
	"log/slog"
	"net/netip"
	"sync"
	"time"

	"platform/sensor/internal/coreclient"
)

// ExporterSource is the part of the Core client the sync needs.
type ExporterSource interface {
	FetchFlowExporters(ctx context.Context) (coreclient.FlowExporters, error)
}

// ExporterSync keeps the registry's Core-supplied bindings current. The last list is kept while Core
// is unreachable, so flow collection continues through a Core restart.
type ExporterSync struct {
	source   ExporterSource
	registry *BindingRegistry
	interval time.Duration
	logger   *slog.Logger
	cancel   context.CancelFunc
	wg       sync.WaitGroup
}

func NewExporterSync(source ExporterSource, registry *BindingRegistry, interval time.Duration, logger *slog.Logger) *ExporterSync {
	if interval <= 0 {
		interval = time.Minute
	}
	if logger == nil {
		logger = slog.Default()
	}
	return &ExporterSync{source: source, registry: registry, interval: interval, logger: logger}
}

func (s *ExporterSync) Start(ctx context.Context) {
	ctx, s.cancel = context.WithCancel(ctx)
	s.wg.Add(1)
	go func() {
		defer s.wg.Done()
		for {
			if err := s.Once(ctx); err != nil && ctx.Err() == nil {
				s.logger.Debug("Flow exporter list not refreshed", "error_code", "FLOW_EXPORTER_SYNC_FAILED")
			}
			select {
			case <-ctx.Done():
				return
			case <-time.After(s.interval):
			}
		}
	}()
}

func (s *ExporterSync) Stop() {
	if s.cancel != nil {
		s.cancel()
	}
	s.wg.Wait()
}

// Once replaces the synced bindings with Core's current list.
func (s *ExporterSync) Once(ctx context.Context) error {
	list, err := s.source.FetchFlowExporters(ctx)
	if err != nil {
		return err
	}
	bindings := make([]ExporterBinding, 0, len(list.Exporters))
	for _, e := range list.Exporters {
		addr, err := netip.ParseAddr(e.Address)
		if err != nil {
			continue
		}
		bindings = append(bindings, ExporterBinding{ExporterAddr: addr, TenantID: list.TenantID, ExporterEntityID: e.EntityID})
	}
	s.registry.ReplaceSynced(bindings)
	return nil
}
