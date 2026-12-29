# See the lab interface chart

POC / NOT_CERTIFIED. These steps describe the Network Device Detail screen after the interface inventory read and chart are present in the UI the lab serves. The isolated lab UI image is pinned separately. A source change does not appear in that image until the image is rebuilt and the pin is updated. This page does not start the lab.

## Login

The lab operator identity is provisioned for Core API reads. Passwords are generated for each lab run and are not stored in Git.

The browser shell does not yet offer that login. The Account control is disabled and its title is `Identity session UI is not wired yet`. Core rejects an unauthenticated inventory or chart read with HTTP 401. The screen then shows the failure text and draws no chart. A 401 is not an empty device list.

Until a browser session carries the lab operator identity, the chart cannot be read from the UI. The smoke runner reads the same ifOperStatus series with an operator token. That token path is not a browser login.

## Device

1. Open the lab UI.
2. Open **Navigate workspaces** (Ctrl/⌘ K).
3. Search for `Network Device Detail` and open it.
4. Stay on the **Overview** tab, or open the **Interfaces** tab. Both tabs show the device charts.
5. In **Device**, select `poc-sim-d01`. That is the simulated SNMP device registered by the lab smoke run. `poc-icmp-d10` is the ICMP target and is not the ifOperStatus source.

The device list is the authorized tenant entity page. A failed read shows the Core failure and draws no chart.

## Interface

1. Under **Interface charts**, wait for `Reading stored interfaces from Core` to finish.
2. In **Interface**, select `SNMP ifIndex 1`. The lab simulator exposes ifIndex 1. The index is a stored telemetry observation, not a permanent interface identity.
3. In **Interface metric**, select **Operational status**. That selector is `.1.3.6.1.2.1.2.2.1.8.1`.

If Core returns no stored interface observations for the last hour, the screen says so. That is not a zero reading.

## Chart

The chart reads `GET /api/v1/tenants/{tenantId}/entities/{entityId}/metric-observations` for the selected ifOperStatus selector. Each returned point is an operational-status value. `1` is shown as `1 (up)`. The latest value and timestamp come from the Core response.

An empty window says that no observations were returned. A failed metric read says that no interface chart is shown. Neither case is drawn as zero.

SNMP ifIndex values can change. The chart labels the selected index and does not treat it as the canonical interface identity.
