package config

import (
    "testing"
    "time"
)
func TestProvisioningStorageBindingIsExplicitAndLegacyCompatible(t *testing.T){clearSensorEnv(t);applyValidRuntimeEnv(t);cfg,err:=LoadConfig();if err!=nil || cfg.ProvisioningStorageResourceID!="" {t.Fatalf("configuration=%+v err=%v",cfg,err)};t.Setenv("SENSOR_PROVISIONING_STORAGE_RESOURCE_ID","physical-volume-01");cfg,err=LoadConfig();if err!=nil || cfg.ProvisioningStorageResourceID!="physical-volume-01" {t.Fatalf("binding=%+v err=%v",cfg,err)}}
func TestProvisioningStorageRejectsInvalidResourceOrUnboundedCadence(t *testing.T){for _,id:=range []string{"/tmp/volume","space volume","💾"} {cfg:=&Config{ProvisioningStorageResourceID:id,ControlReconcileInterval:30*time.Second};cfg.Runtime.Transport.RequestTimeout=10*time.Second;if ValidateProvisioningStorageObservationConfig(cfg)==nil {t.Fatalf("resource accepted=%q",id)}};cfg:=&Config{ProvisioningStorageResourceID:"volume",ControlReconcileInterval:31*time.Second};cfg.Runtime.Transport.RequestTimeout=10*time.Second;if ValidateProvisioningStorageObservationConfig(cfg)==nil {t.Fatal("late cadence accepted")};cfg.ControlReconcileInterval=30*time.Second;cfg.Runtime.Transport.RequestTimeout=13*time.Second;if ValidateProvisioningStorageObservationConfig(cfg)==nil {t.Fatal("unbounded transport occupancy accepted")}}
func TestQualifiedWorkloadModelBindingRequiresExplicitBoundedConfiguration(t *testing.T){
    clearSensorEnv(t);applyValidRuntimeEnv(t);t.Setenv("SENSOR_PROVISIONING_WORKLOAD_MODEL_VERSION","qualified-v1")
    cfg,err:=LoadConfig();if err!=nil||cfg.ProvisioningWorkloadModelVersion!="qualified-v1"{t.Fatalf("configuration=%+v error=%v",cfg,err)}
    t.Setenv("SENSOR_CONTROL_RECONCILE_INTERVAL_SECONDS","60");if _,err:=LoadConfig();err==nil{t.Fatal("model reporting admitted unbounded observation interval")}
}
