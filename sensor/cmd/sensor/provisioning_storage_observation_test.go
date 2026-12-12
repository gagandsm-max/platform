package main

import (
    "context"
    "errors"
    "io"
    "log/slog"
    "testing"
    "time"
    "platform/sensor/internal/coreclient"
)

type storageFixture struct {calls int;err error}
func(f *storageFixture) StorageCapacity()(int64,int64,error){f.calls++;return 1000,120,f.err}
type observationFixture struct {calls int;body coreclient.StorageObservation;err error}
func(f *observationFixture) RecordStorageObservation(ctx context.Context,body coreclient.StorageObservation)error {f.calls++;f.body=body;return f.err}
func observationLogger()*slog.Logger{return slog.New(slog.NewTextHandler(io.Discard,nil))}
func TestProvisioningStorageObservationBindsActualMeasurementAndExplicitIdentity(t *testing.T){
    fs:=&storageFixture{};client:=&observationFixture{}
    iteration:=storageObservationIteration("physical-spool-volume",fs,client,observationLogger());iteration(context.Background())
    if fs.calls!=1 || client.calls!=1 || client.body.TotalBytes!=1000 || client.body.UsedBytes!=120 || client.body.ResourceID!="physical-spool-volume" || client.body.Kind!="SENSOR_STORAGE" {t.Fatalf("calls=%d body=%+v",client.calls,client.body)}
    if client.body.ValidUntil.Sub(client.body.ObservedAt)!=time.Minute {t.Fatal("unbounded expiry")}
}
func TestProvisioningStorageObservationMissingIdentityCannotFabricateOne(t *testing.T){if storageObservationIteration("",&storageFixture{},&observationFixture{},observationLogger())!=nil {t.Fatal("missing physical binding enabled")}}
func TestProvisioningStorageObservationFailureNeverPublishesAReading(t *testing.T){fs:=&storageFixture{err:errors.New("unknown filesystem")};client:=&observationFixture{};storageObservationIteration("volume",fs,client,observationLogger())(context.Background());if client.calls!=0 {t.Fatal("unknown filesystem became observation")}}
func TestProvisioningStorageObservationCancellationSkipsMeasurementAndNetwork(t *testing.T){fs:=&storageFixture{};client:=&observationFixture{};ctx,cancel:=context.WithCancel(context.Background());cancel();storageObservationIteration("volume",fs,client,observationLogger())(ctx);if fs.calls!=0 || client.calls!=0 {t.Fatal("cancelled iteration executed")}}
func TestProvisioningStorageObservationFailureReturnsWithoutSupervisorOrUnboundedRetry(t *testing.T){fs:=&storageFixture{};client:=&observationFixture{err:errors.New("Core unavailable")};storageObservationIteration("volume",fs,client,observationLogger())(context.Background());if fs.calls!=1 || client.calls!=1 {t.Fatal("unexpected duplicate report")}}
