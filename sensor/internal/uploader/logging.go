package uploader

import (
	"errors"
	"fmt"
	"time"

	"platform/sensor/internal/coreclient"
	"platform/sensor/internal/spool"
)

const failureLogInterval = 5 * time.Minute

// logOutcome reports upload failures with stable codes only. Error messages,
// response bodies and payloads are never logged. A repeated failure is logged
// at most once per failureLogInterval.
func (u *Uploader) logOutcome(err error) {
	if u.cfg.Logger == nil {
		return
	}
	if err == nil {
		if u.loggedFailure != "" {
			u.cfg.Logger.Info("Telemetry upload recovered", "event_code", "UPLOADER_RECOVERED",
				"safe_context", map[string]any{"suppressed_failures": u.suppressed})
			u.loggedFailure, u.suppressed = "", 0
		}
		return
	}
	u.mu.Lock()
	state, code := u.state, u.lastErr
	u.mu.Unlock()
	fields := map[string]any{"state": string(state), "spool_retained": true}
	permanent := true
	var ue *Error
	if errors.As(err, &ue) {
		code, permanent = ue.Code, !ue.transient
	}
	key := string(code)
	var ce *coreclient.Error
	if errors.As(err, &ce) && ce != nil {
		fields["client_code"] = string(ce.Code)
		key += "|" + string(ce.Code)
		if ce.HTTPStatus != 0 {
			fields["http_status"] = ce.HTTPStatus
			key += fmt.Sprintf("|%d", ce.HTTPStatus)
		}
		if ce.CoreCode != "" {
			fields["core_code"] = ce.CoreCode
			key += "|" + ce.CoreCode
		}
	}
	if sc := spool.CodeOf(err); sc != "" {
		fields["spool_code"] = string(sc)
		key += "|" + string(sc)
	}
	now := time.Now()
	if key == u.loggedFailure && now.Sub(u.loggedAt) < failureLogInterval {
		u.suppressed++
		return
	}
	fields["suppressed_failures"] = u.suppressed
	u.loggedFailure, u.loggedAt, u.suppressed = key, now, 0
	if code == "" {
		code = CodeTransport
	}
	if permanent {
		u.cfg.Logger.Error("Telemetry upload rejected; queued records are retained and later records wait",
			"event_code", string(code), "safe_context", fields)
		return
	}
	u.cfg.Logger.Warn("Telemetry upload unavailable; queued records are retained for retry",
		"event_code", string(code), "safe_context", fields)
}
