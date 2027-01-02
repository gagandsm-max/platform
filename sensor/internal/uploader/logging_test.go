package uploader

import (
	"bytes"
	"context"
	"log/slog"
	"strings"
	"testing"

	"platform/sensor/internal/coreclient"
	"platform/sensor/internal/spool"
)

func TestFailureLoggingIsRateLimitedAndCodeOnly(t *testing.T) {
	var buf bytes.Buffer
	c := cfg()
	c.Logger = slog.New(slog.NewJSONHandler(&buf, nil))
	sp := &fakeSpool{batch: spool.Batch{FirstSequence: 1, LastSequence: 1, Records: []spool.Record{rec(1)}, PayloadBytes: 1}}
	tr := &fakeTransport{fn: func(int, coreclient.Batch) (coreclient.UploadAck, error) {
		return coreclient.UploadAck{}, &coreclient.Error{Code: coreclient.CodeAuthorization, Message: "hidden-detail", HTTPStatus: 403, CoreCode: "ERR_AUTH_IDENTITY_MISMATCH"}
	}}
	u, _ := New(c, sp, tr)
	for i := 0; i < 3; i++ {
		_, err := u.RunOnce(context.Background())
		u.logOutcome(err)
	}
	u.logOutcome(nil)
	out := buf.String()
	if strings.Count(out, "ERR_AUTH_IDENTITY_MISMATCH") != 1 || !strings.Contains(out, `"suppressed_failures":2`) || !strings.Contains(out, "UPLOADER_RECOVERED") {
		t.Fatal(out)
	}
	if strings.Contains(out, "hidden-detail") {
		t.Fatal(out)
	}
}
