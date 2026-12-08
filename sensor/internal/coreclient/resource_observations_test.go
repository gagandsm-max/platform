package coreclient

import (
    "context"
    "encoding/json"
    "net/http"
    "strings"
    "testing"
    "sync/atomic"
    "time"
)

func storageObservationFixture() StorageObservation {
    now := time.Now().UTC()
    return StorageObservation{Kind:"SENSOR_STORAGE",ResourceID:"spool-volume-01",TotalBytes:1000,UsedBytes:120,ObservedAt:now,ValidUntil:now.Add(time.Minute)}
}

func TestStorageObservationUsesExistingVerifiedMTLSAndExactCoreContract(t *testing.T) {
    pki := makeTestPKI(t)
    server := startMTLSServer(t,pki,http.HandlerFunc(func(w http.ResponseWriter,r *http.Request){
        if r.Method != http.MethodPost || r.URL.Path != resourceObservationPath {t.Errorf("route=%s %s",r.Method,r.URL.Path)}
        if r.TLS == nil || len(r.TLS.PeerCertificates)==0 {t.Error("missing authenticated certificate")}
        var body map[string]json.RawMessage
        if err:=json.NewDecoder(r.Body).Decode(&body);err!=nil {t.Error(err);return}
        for _, forbidden:=range []string{"tenantId","sensorId","modelVersion","usedUnits","credential"} {if _,ok:=body[forbidden];ok {t.Errorf("forbidden field %s",forbidden)}}
        if len(body)!=6 {t.Errorf("unexpected field count %d",len(body))}
        w.WriteHeader(http.StatusNoContent)
    }))
    if err:=newTestClient(t,server.URL,pki,4096).RecordStorageObservation(context.Background(),storageObservationFixture());err!=nil {t.Fatal(err)}
}
func TestStorageObservationRejectsInvalidMeasurementsBeforeNetwork(t *testing.T) {
    for _, mutate:=range []func(*StorageObservation){
        func(v *StorageObservation){v.Kind="SENSOR_CAPACITY"},func(v *StorageObservation){v.ResourceID=""},
        func(v *StorageObservation){v.TotalBytes=0},func(v *StorageObservation){v.UsedBytes=-1},
        func(v *StorageObservation){v.UsedBytes=v.TotalBytes+1},func(v *StorageObservation){v.ValidUntil=v.ObservedAt},
        func(v *StorageObservation){v.ValidUntil=v.ObservedAt.Add(2*time.Minute)},
    } {
        v:=storageObservationFixture();mutate(&v)
        if err:=(*Client)(nil).RecordStorageObservation(context.Background(),v);!IsCode(err,CodeInvalidConfig){t.Fatalf("error=%v",err)}
    }
}
func TestStorageObservationNeverPromotesHTTPFailureOrUnexpectedSuccess(t *testing.T) {
    for _,status:=range []int{200,201,401,403,409,429,503} {
        pki:=makeTestPKI(t)
        server:=startMTLSServer(t,pki,http.HandlerFunc(func(w http.ResponseWriter,r *http.Request){w.WriteHeader(status);_,_=w.Write([]byte("secret-canary"))}))
        err:=newTestClient(t,server.URL,pki,4096).RecordStorageObservation(context.Background(),storageObservationFixture())
        if err==nil || strings.Contains(err.Error(),"secret-canary"){t.Fatalf("status=%d error=%v",status,err)}
        server.Close()
    }
}
func TestStorageObservationHonorsAlreadyCancelledContext(t *testing.T) {
    pki:=makeTestPKI(t);var called atomic.Bool
    server:=startMTLSServer(t,pki,http.HandlerFunc(func(w http.ResponseWriter,r *http.Request){called.Store(true);w.WriteHeader(204)}))
    ctx,cancel:=context.WithCancel(context.Background());cancel()
    if err:=newTestClient(t,server.URL,pki,4096).RecordStorageObservation(ctx,storageObservationFixture());err==nil {t.Fatal("cancelled report accepted")}
    if called.Load() {t.Fatal("cancelled report reached server")}
}

func schedulerObservationFixture() SchedulerCapacityObservation {
    now:=time.Now().UTC()
    return SchedulerCapacityObservation{Kind:"SENSOR_CAPACITY",ModelVersion:"qualified-model-v1",RecurringGeneration:3,RecurringChecksum:strings.Repeat("a",64),ControlGeneration:2,ControlChecksum:strings.Repeat("b",64),Scheduler:SchedulerObservation{State:"RUNNING",ActiveWorkers:1,QueueDepth:1,TrackedAssignments:2,TrackedJobs:2,ConfiguredWorkers:2,QueueCapacity:8},ObservedAt:now,ValidUntil:now.Add(time.Minute)}
}
func TestSchedulerObservationSendsActualCountsAndExactAppliedFencesWithoutCallerUnits(t *testing.T){
    pki:=makeTestPKI(t);server:=startMTLSServer(t,pki,http.HandlerFunc(func(w http.ResponseWriter,r *http.Request){
        var body map[string]json.RawMessage;if err:=json.NewDecoder(r.Body).Decode(&body);err!=nil{t.Error(err);return}
        for _,key:=range []string{"usedUnits","totalBytes","capacity","coefficients","tenantId","sensorId"}{if _,ok:=body[key];ok{t.Errorf("forbidden field %s",key)}}
        for _,key:=range []string{"modelVersion","scheduler","recurringGeneration","recurringChecksum","controlGeneration","controlChecksum"}{if _,ok:=body[key];!ok{t.Errorf("missing binding %s",key)}}
        w.WriteHeader(204)
    }))
    if err:=newTestClient(t,server.URL,pki,4096).RecordSchedulerObservation(context.Background(),schedulerObservationFixture());err!=nil{t.Fatal(err)}
}
func TestSchedulerObservationRejectsMissingOrImpossibleAppliedFencesAndMeasurements(t *testing.T){
    for _,change:=range []func(*SchedulerCapacityObservation){func(v *SchedulerCapacityObservation){v.ControlGeneration=0},func(v *SchedulerCapacityObservation){v.ControlChecksum=""},func(v *SchedulerCapacityObservation){v.RecurringGeneration=0},func(v *SchedulerCapacityObservation){v.Scheduler.ActiveWorkers=3},func(v *SchedulerCapacityObservation){v.Scheduler.TrackedJobs=0},func(v *SchedulerCapacityObservation){v.ModelVersion=""}}{
        value:=schedulerObservationFixture();change(&value);if err:=(*Client)(nil).RecordSchedulerObservation(context.Background(),value);!IsCode(err,CodeInvalidConfig){t.Fatalf("bad measured state accepted: %v",err)}
    }
}
