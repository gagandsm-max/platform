package spool

import (
    "errors"
    "testing"
)
func TestStorageCapacityUsesExistingPhysicalFilesystemMeasurement(t *testing.T){s:=openTest(t,1024);defer s.Close();total,used,err:=s.StorageCapacity();if err!=nil || total!=1000000 || used!=1000 {t.Fatalf("total=%d used=%d err=%v",total,used,err)}}
func TestStorageCapacityRejectsUnknownOrInconsistentCounters(t *testing.T){for _,reading:=range []spaceStatus{{0,0,0},{100,101,0},{uint64(1)<<63,1,0}} {s:=openTest(t,1024);s.space=func(int64)(spaceStatus,error){return reading,nil};if _,_,err:=s.StorageCapacity();CodeOf(err)!=CodeIO {t.Fatalf("reading=%+v err=%v",reading,err)};s.Close()}}
func TestStorageCapacityRejectsClosedDegradedOrCleanupUncertainty(t *testing.T){for _,state:=range []string{"closed","degraded","cleanup"} {s:=openTest(t,1024);switch state {case "closed":s.Close();case "degraded":s.degraded=true;case "cleanup":s.cleanupUnresolved=true};if _,_,err:=s.StorageCapacity();err==nil {t.Fatalf("state=%s accepted",state)};s.Close()}}
func TestStorageCapacityPropagatesFilesystemFailureWithoutClearingCustody(t *testing.T){s:=openTest(t,1024);defer s.Close();s.space=func(int64)(spaceStatus,error){return spaceStatus{},errors.New("statfs unavailable")};if _,_,err:=s.StorageCapacity();err==nil {t.Fatal("missing measurement accepted")}}
