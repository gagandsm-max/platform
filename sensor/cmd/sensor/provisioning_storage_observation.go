package main

import (
    "context"
    "log/slog"
    "time"
    "platform/sensor/internal/coreclient"
)

type physicalStorageProvider interface { StorageCapacity() (totalBytes int64, usedBytes int64, err error) }
type storageObservationClient interface { RecordStorageObservation(context.Context, coreclient.StorageObservation) error }

// The existing control-reconciliation loop owns execution and cancellation. This
// callback creates no goroutine, ticker, supervisor or independent lifecycle.
func storageObservationIteration(resourceID string, storage physicalStorageProvider, client storageObservationClient, logger *slog.Logger) func(context.Context) {
    if resourceID == "" { return nil }
    return func(ctx context.Context) {
        if ctx.Err() != nil { return }
        total, used, err := storage.StorageCapacity()
        if err != nil {
            logger.Warn("Provisioning storage measurement unavailable", "error_code", "SENSOR_PROVISIONING_STORAGE_MEASUREMENT_FAILED")
            return
        }
        observed := time.Now().UTC()
        request, cancel := context.WithTimeout(ctx, 5*time.Second)
        defer cancel()
        err = client.RecordStorageObservation(request, coreclient.StorageObservation{
            Kind: "SENSOR_STORAGE", ResourceID: resourceID, TotalBytes: total, UsedBytes: used,
            ObservedAt: observed, ValidUntil: observed.Add(time.Minute),
        })
        if err != nil && ctx.Err() == nil {
            logger.Warn("Provisioning storage observation was not accepted", "error_code", "SENSOR_PROVISIONING_STORAGE_REPORT_FAILED")
        }
    }
}
