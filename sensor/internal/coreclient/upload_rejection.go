package coreclient

import "regexp"

// uploadCoreCode admits only stable Core error codes into logs.
var uploadCoreCode = regexp.MustCompile(`^ERR_[A-Z0-9_]{1,60}$`)
