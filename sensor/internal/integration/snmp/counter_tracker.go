package snmpintegration

import (
	"strconv"
	"strings"
	"sync"
	"time"

	"platform/sensor/internal/protocol/snmp/counter"
)

type CounterTrackerStats struct {
	TrackedSeries  int
	DeltasDerived  uint64
	RatesDerived   uint64
	WrapsObserved  uint64
	ResetsObserved uint64
	Evictions      uint64
}

type sysUpTimeRecord struct {
	value      uint32
	observedAt time.Time
}

// CounterTracker integrates the BUILD-042 exact Counter32/Counter64 derivation
// engine into the Network Sensor SNMP polling pipeline. It tracks previous samples
// per canonical stream, evaluates sysUpTime continuity (reboot vs continuous),
// bounds memory via LRU eviction, and derives exact deltas and rates without
// mutating raw observations.
type CounterTracker struct {
	mu             sync.Mutex
	maxSeries      int
	samples        map[counter.Identity]counter.Sample
	lastAccess     map[counter.Identity]time.Time
	sysUpTimes     map[string]sysUpTimeRecord // entityID -> sysUpTimeRecord
	deltasDerived  uint64
	ratesDerived   uint64
	wrapsObserved  uint64
	resetsObserved uint64
	evictions      uint64
}

func newCounterTracker(maxSeries int) *CounterTracker {
	if maxSeries <= 0 {
		maxSeries = 10000
	}
	return &CounterTracker{
		maxSeries:  maxSeries,
		samples:    make(map[counter.Identity]counter.Sample),
		lastAccess: make(map[counter.Identity]time.Time),
		sysUpTimes: make(map[string]sysUpTimeRecord),
	}
}

func (ct *CounterTracker) ProcessObservations(entityID string, observations []observationWire) {
	if ct == nil || entityID == "" || len(observations) == 0 {
		return
	}
	ct.mu.Lock()
	defer ct.mu.Unlock()

	// 1. Evaluate continuity via sysUpTime if present
	continuity := counter.ContinuityUnknown
	for _, obs := range observations {
		if isSysUpTimeOID(obs.OID) && obs.Value.Unsigned != nil {
			currUpTime := uint32(*obs.Value.Unsigned)
			if prevUpTime, ok := ct.sysUpTimes[entityID]; ok {
				if currUpTime < prevUpTime.value {
					continuity = counter.ContinuityResetOrReboot
				} else {
					continuity = counter.ContinuityContinuous
				}
			}
			ct.sysUpTimes[entityID] = sysUpTimeRecord{value: currUpTime, observedAt: obs.CollectedAt}
			break
		}
	}

	// 2. Evaluate exact counters
	for _, obs := range observations {
		var (
			val   uint64
			width counter.Width
			isCtr bool
		)

		if obs.Value.Counter64 != nil {
			parsed, err := strconv.ParseUint(*obs.Value.Counter64, 10, 64)
			if err == nil {
				val = parsed
				width = counter.Width64
				isCtr = true
			}
		} else if obs.BERTypeName == "Counter32" || (obs.BERType == 65 && obs.Value.Unsigned != nil) {
			if obs.Value.Unsigned != nil {
				val = *obs.Value.Unsigned
				width = counter.Width32
				isCtr = true
			}
		}

		if !isCtr {
			continue
		}

		id := counter.Identity{
			MetricOID:    obs.OID,
			SourceEntity: entityID,
			ContextID:    counter.DefaultContextID,
			Width:        width,
		}

		currSample := counter.Sample{
			Identity:   id,
			Value:      val,
			ObservedAt: obs.CollectedAt,
		}

		if prevSample, exists := ct.samples[id]; exists {
			// Enforce strictly increasing time for rate derivation
			if currSample.ObservedAt.After(prevSample.ObservedAt) {
				res := counter.Derive(prevSample, currSample, continuity)
				if res.Delta != nil {
					ct.deltasDerived++
				}
				if res.RatePerSecond != nil {
					ct.ratesDerived++
				}
				if res.Wrapped {
					ct.wrapsObserved++
				}
				if res.Quality == counter.QualityResetOrReboot {
					ct.resetsObserved++
				}
			}
		}

		ct.samples[id] = currSample
		ct.lastAccess[id] = obs.CollectedAt

		// Enforce bounded series capacity via LRU eviction
		if len(ct.samples) > ct.maxSeries {
			ct.evictOldestLocked()
		}
	}
}

func (ct *CounterTracker) evictOldestLocked() {
	var oldestID counter.Identity
	var oldestTime time.Time
	first := true
	for id, t := range ct.lastAccess {
		if first || t.Before(oldestTime) {
			oldestID = id
			oldestTime = t
			first = false
		}
	}
	if !first {
		delete(ct.samples, oldestID)
		delete(ct.lastAccess, oldestID)
		ct.evictions++
	}
}

func (ct *CounterTracker) Stats() CounterTrackerStats {
	if ct == nil {
		return CounterTrackerStats{}
	}
	ct.mu.Lock()
	defer ct.mu.Unlock()
	return CounterTrackerStats{
		TrackedSeries:  len(ct.samples),
		DeltasDerived:  ct.deltasDerived,
		RatesDerived:   ct.ratesDerived,
		WrapsObserved:  ct.wrapsObserved,
		ResetsObserved: ct.resetsObserved,
		Evictions:      ct.evictions,
	}
}

func isSysUpTimeOID(oid string) bool {
	clean := strings.TrimPrefix(oid, ".")
	return clean == "1.3.6.1.2.1.1.3.0"
}
