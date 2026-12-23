# Prepared contained HTTPS transport — Stage A only

`container_transport.py` is a test-only standard-library transport definition,
not a new service, product dependency, credential issuer or authority. It is not
wired into the live runner; `--live` remains disabled. It grants no Stage B GO.

A future admitted controller must validate the exact `poc-lab` network and its
consumers before launching a labelled bounded toolchain on that network. That
launcher integration and independent review remain incomplete. Never mount the
Docker socket or canonical lock into the assertion container, use host network,
or replace server verification with a certificate-ignore flag.

The logical browser origins stay `https://localhost:33000` and
`https://localhost:38445`, preserving normal cookies, Host, OAuth redirect URI and
TLS SNI/hostname verification. Only TCP destinations change: `ui:443` and
`keycloak-proxy:8443` on the admitted lab bridge. These match the existing Nginx
listeners; no proxy/listener is added. CA verification and TLS>=1.2 remain
mandatory, including after context mutation. Environment proxies, arbitrary
origins/ports, proxy tunnels and non-HTTPS file/FTP/data handlers are excluded.
Caller assertions must still bound response bodies, suppress secrets and use
normal login/CSRF/permission controls. This transport does not validate those
workflows or provide their cookies.

Seven offline component controls cover fixed mapping with logical Host/SNI,
foreign-target/tunnel refusal before any socket, strict verifier contexts,
per-connection/later-context verifier overrides, socket close on TLS failure,
URL/timeout bounds, CA selection and explicit handler set. Socket/TLS operations
are mocked. No real TLS handshake, DNS, login, API call or networked container
was executed. No workbook PASS, INTEG_TEST or VERIFY claim.
