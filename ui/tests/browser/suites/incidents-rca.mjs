// [incidents-rca] Incident Console (UI-056), Incident Detail (UI-057), RCA / Investigation
// Workspace (UI-058) and Business Service Health (UI-005) against the controlled fixture shaped
// like Core at ag-oi/02bc1bd5. Fixture data is labelled "(fixture)" and is never live.
const I = ['018f0e0a-0000-7000-8000-00000000a001', '018f0e0a-0000-7000-8000-00000000a002', '018f0e0a-0000-7000-8000-00000000a003', '018f0e0a-0000-7000-8000-00000000a004'];
const SERVICE = '018f0e0a-0000-7000-8000-00000000d001';
const SHIMS = 'fixture-data,fixture-incidents-rca,fixture-session';
const RAW = /\b(INCONCLUSIVE|CONCLUDED|MONITORING_FAILURE|PRIMARY_CAUSE|COMPONENT_FAILURE_REDUNDANCY_\w+|REDUNDANCY_LOST|SLA_DEGRADED|ACKNOWLEDGED|NOT_CONFIGURED)\b/;

export default (h) => {
  const { assert, open, waitFor, evaluate, text, clickText, fill, pressKey, shot, send, contrastOf } = h;
  const fixture = (route, extra = {}) => open({ shims: SHIMS, route, ...extra });
  const store = (expr) => evaluate(`globalThis.__incidentFixture.${expr}`);
  const visibleText = (selector) => evaluate(`(() => { const el = document.querySelector(${JSON.stringify(selector)}); if (!el) return ''; const c = el.cloneNode(true); c.querySelectorAll('details.technical-details, .incident-rca__reference, .feature-availability__code').forEach((n) => n.remove()); return c.innerText; })()`);
  const tab = async (label) => {
    await clickText('[role=tab]', label);
    await waitFor(`document.querySelector('[role=tab][aria-selected=true]')?.textContent.includes(${JSON.stringify(label)})`, `tab ${label}`);
  };
  const openDetail = async (incidentId, extra = {}) => {
    await fixture('/incident-detail', { incident: incidentId, ...extra });
    await waitFor('document.querySelector("[data-testid=incident-title]")', 'incident detail');
  };
  const openAction = async (action) => {
    await waitFor(`document.querySelector('[data-testid=incident-actions] [data-action="${action}"]')`, `${action} button`);
    await evaluate(`(() => { const b = document.querySelector('[data-testid=incident-actions] [data-action="${action}"]'); b.focus(); b.click(); return true; })()`);
    await waitFor('document.querySelector("[data-testid=incident-action-dialog]")', `${action} dialog`);
  };
  const submitDialog = () => evaluate('document.querySelector("[data-testid=incident-action-submit]").click()');
  const fits = async (where) => {
    const [scroll, client] = await evaluate('[document.documentElement.scrollWidth, document.documentElement.clientWidth]');
    assert.ok(scroll <= client + 1, `${where}: page ${scroll}px wide in a ${client}px viewport`);
  };

  return [
    ['[incidents-rca] console lists incidents in customer language and keeps filters through drill-down and back', async () => {
      await fixture('/incident-console', { priority: 'P1' });
      await waitFor('document.querySelector(".incident-rca__row-link")', 'incident rows');
      const body = await text();
      assert.match(body, /Controlled fixture — not live product telemetry/);
      assert.match(body, /Core router unreachable \(fixture\)/);
      assert.doesNotMatch(body, /Branch WAN latency/, 'P2 incident filtered out by the carried priority');
      assert.match(await visibleText('[data-testid=incident-console]'), /P1 \(highest\)/);
      assert.match(await visibleText('[data-testid=incident-console]'), /core-rtr-1 \(fixture\)/);
      assert.equal(await evaluate('document.querySelector(".incident-rca__table-scroll").getAttribute("role")'), 'region');
      assert.equal(await evaluate('document.querySelector("#incident-filter-priority").value'), 'P1');
      await shot('ir01-console-open-p1');
      await clickText('.incident-rca__row-link', 'Core router unreachable');
      await waitFor('location.pathname === "/incident-detail" && document.querySelector("[data-testid=incident-title]")', 'detail opened');
      assert.match(await evaluate('location.search'), /incident=018f0e0a-0000-7000-8000-00000000a001/);
      assert.match(await evaluate('location.search'), /priority=P1/);
      await clickText('.incident-rca__breadcrumb a', 'Incident Console');
      await waitFor('location.pathname === "/incident-console" && document.querySelector(".incident-rca__row-link")', 'back to console');
      assert.equal(await evaluate('document.querySelector("#incident-filter-priority").value'), 'P1');
    }],

    ['[incidents-rca] concealed incident routes (404) show capability unavailable, never an empty list', async () => {
      await fixture('/incident-console', { mode: 'incidents-404' });
      await waitFor('document.querySelector(".feature-availability--unavailable")', 'unavailable notice');
      assert.match(await text(), /Incidents is not available here/);
      assert.equal(await evaluate('document.querySelectorAll(".incident-rca__table, .page-state--empty").length'), 0);
      assert.doesNotMatch(await evaluate('document.querySelector(".workspace-header")?.innerText ?? ""'), /\bLive\b/);
      await shot('ir02-console-unavailable-404');
      await fixture('/incident-detail', { incident: I[0], mode: 'incidents-404' });
      await waitFor('document.querySelector(".feature-availability--unavailable")', 'detail unavailable notice');
      assert.equal(await evaluate('document.querySelectorAll("[data-testid=incident-actions]").length'), 0);
    }],

    ['[incidents-rca] suppressed tab is reported unavailable rather than empty', async () => {
      await fixture('/incident-console');
      await waitFor('document.querySelector(".incident-rca__row-link")', 'incident rows');
      await tab('Suppressed');
      await waitFor('document.querySelector(".feature-availability--unavailable")', 'suppressed unavailable');
      assert.match(await text(), /Suppressed incidents are not available/);
      await tab('Resolved');
      await waitFor('document.body.innerText.includes("App host CPU saturation (fixture)")', 'resolved list');
    }],

    ['[incidents-rca] acknowledge sends If-Match with the current version, Java-only fields, and focuses the server outcome', async () => {
      await openDetail(I[0]);
      assert.equal(await evaluate('document.querySelector("[data-testid=incident-detail]").dataset.incidentVersion'), '3');
      await openAction('acknowledge');
      await submitDialog();
      await waitFor('document.querySelector("[data-testid=incident-action-result]")', 'acknowledge outcome');
      assert.equal(await evaluate('document.activeElement?.dataset?.testid'), 'incident-action-result');
      assert.match(await visibleText('[data-testid=incident-action-result]'), /Acknowledged\. Incident is now acknowledged\./);
      const call = await store('actions[0]');
      assert.equal(call.action, 'acknowledge');
      assert.equal(call.ifMatch, '"3"');
      assert.deepEqual(call.body, { expectedVersion: 3, reason: null });
      assert.deepEqual(await store('unknownFields'), []);
      await waitFor('document.querySelector("[data-testid=incident-detail]").dataset.incidentVersion === "4"', 'version advanced');
      assert.ok(!(await evaluate('[...document.querySelectorAll("[data-testid=incident-actions] [data-action]")].some((b) => b.dataset.action === "acknowledge")')));
    }],

    ['[incidents-rca] a stale version (409) reloads the incident and says nothing was applied', async () => {
      await openDetail(I[0], { mode: 'stale' });
      await openAction('assign');
      await fill('#incident-action-assignee', 'noc-c');
      await submitDialog();
      await waitFor('document.querySelector("[data-testid=incident-action-failure]")', 'stale outcome');
      const copy = await visibleText('[data-testid=incident-action-failure]');
      assert.match(copy, /Incident changed/);
      assert.match(copy, /Nothing was applied\. The latest version has been loaded/);
      assert.equal(await evaluate('document.activeElement?.dataset?.testid'), 'incident-action-failure');
      await waitFor('document.querySelector("[data-testid=incident-detail]").dataset.incidentVersion === "4"', 'reloaded version');
      await waitFor('document.querySelector("[data-testid=incident-facts]").innerText.includes("noc-b")', 'other user change visible');
      assert.ok(!(await text()).includes('noc-c'), 'the rejected change is not shown as applied');
      await shot('ir03-detail-stale-409');
    }],

    ['[incidents-rca] reason-required confirmation validates, wires errors to the field and Escape returns focus', async () => {
      await openDetail(I[0]);
      await openAction('resolve');
      assert.match(await visibleText('[data-testid=incident-action-confirm-copy]'), /linked alerts have recovered unless you choose a manual override/);
      assert.equal(await evaluate('document.getElementById("incident-action-override").checked'), false);
      await submitDialog();
      await waitFor('document.activeElement?.id === "incident-action-reason"', 'focus on invalid reason');
      assert.equal(await evaluate('document.getElementById("incident-action-reason").getAttribute("aria-invalid")'), 'true');
      assert.match(await evaluate('document.getElementById("incident-action-reason").getAttribute("aria-describedby")'), /incident-action-reason-error/);
      assert.match(await evaluate('document.getElementById("incident-action-reason-error").textContent'), /Enter a reason/);
      assert.equal(await store('actions.length'), 0, 'nothing sent while invalid');
      await shot('ir04-resolve-confirm-validation');
      await pressKey('Escape', 27);
      await waitFor('!document.querySelector("[data-testid=incident-action-dialog]")', 'dialog closed');
      assert.equal(await evaluate('document.activeElement?.dataset?.action'), 'resolve');
    }],

    ['[incidents-rca] RECOVERY_NOT_QUALIFIED offers an explicit, reasoned manual override', async () => {
      await openDetail(I[0], { mode: 'recovery' });
      await openAction('resolve');
      await fill('#incident-action-reason', 'Upstream carrier fixed the circuit');
      await submitDialog();
      await waitFor('document.querySelector("[data-testid=incident-action-failure]")', 'recovery failure');
      const copy = await visibleText('[data-testid=incident-action-failure]');
      assert.match(copy, /Not resolved: alerts have not recovered/);
      assert.match(copy, /Nothing was applied/);
      assert.deepEqual((await store('actions[0].body')).manualOverride, false);
      assert.match(await visibleText('[data-testid=incident-title]'), /Core router unreachable/);
      await shot('ir05-resolve-recovery-not-qualified');
      await clickText('[data-testid=incident-action-failure] button', 'Resolve with manual override');
      await waitFor('document.querySelector("[data-testid=incident-action-dialog]")', 'override dialog');
      assert.equal(await evaluate('document.getElementById("incident-action-override").checked'), false, 'override is never pre-selected');
      await evaluate('document.getElementById("incident-action-override").click()');
      await waitFor('document.querySelector("[data-testid=incident-action-submit]").textContent.includes("Resolve with manual override")', 'override submit label');
      await fill('#incident-action-reason', 'Carrier confirmed repair; alert source still stale');
      await shot('ir06-resolve-manual-override');
      await submitDialog();
      await waitFor('document.querySelector("[data-testid=incident-action-result]")', 'resolved');
      const call = await store('actions[1]');
      assert.deepEqual(call.body, { expectedVersion: 3, reason: 'Carrier confirmed repair; alert source still stale', manualOverride: true, evidenceRefs: [] });
      assert.equal(call.ifMatch, '"3"');
      await waitFor('document.querySelector("[data-testid=incident-facts]").innerText.includes("Resolved")', 'state resolved');
    }],

    ['[incidents-rca] reopen after the 7-day window is refused and the incident is unchanged', async () => {
      await openDetail(I[3], { mode: 'reopen-expired' });
      await openAction('reopen');
      await fill('#incident-action-reason', 'Printer is back on the network');
      await submitDialog();
      await waitFor('document.querySelector("[data-testid=incident-action-failure]")', 'reopen failure');
      assert.match(await visibleText('[data-testid=incident-action-failure]'), /Reopen window has passed.*7 days.*Nothing was applied/s);
      assert.match(await visibleText('[data-testid=incident-facts]'), /Closed/);
    }],

    ['[incidents-rca] an inconclusive analysis is first-class and shows missing and contradicting evidence beside confidence', async () => {
      await fixture('/rca-investigation-workspace', { incident: I[0] });
      await waitFor('document.querySelector("[data-testid=rca-outcome]")', 'rca outcome');
      assert.equal(await evaluate('document.querySelector("[data-testid=rca-outcome]").dataset.rcaOutcome'), 'INCONCLUSIVE');
      const outcome = await visibleText('[data-testid=rca-outcome]');
      assert.match(outcome, /Analysis result: Inconclusive/);
      assert.doesNotMatch(outcome, RAW);
      const missing = await visibleText('[data-testid=rca-evidence-missing]');
      assert.match(missing, /Collector for core-rtr-1 \(fixture\) is not healthy/);
      assert.match(await visibleText('[data-testid=rca-evidence-contradicting]'), /2 dependent components are still healthy/);
      const hypotheses = await visibleText('[data-testid=rca-hypotheses]');
      assert.match(hypotheses, /Possible monitoring problem, not a confirmed device fault/);
      assert.doesNotMatch(hypotheses, RAW);
      assert.doesNotMatch(await visibleText('[data-testid=rca-workspace]'), /\b(root cause is|confirmed cause|definitely)\b/i);
      assert.match(await visibleText('[data-testid=rca-next-checks]'), /independent check before treating it as down/);
      assert.match(await visibleText('[data-testid=service-impact-table]'), /Payments \(fixture\)/);
      assert.doesNotMatch(await visibleText('[data-testid=service-impact-table]'), /\bDown\b/);
      await shot('ir07-rca-inconclusive');
    }],

    ['[incidents-rca] an incident without analysis offers to run it; a confident result still lists missing evidence', async () => {
      await fixture('/rca-investigation-workspace', { incident: I[1] });
      await waitFor('document.querySelector("[data-testid=rca-not-evaluated]")', 'not analysed yet');
      assert.equal(await evaluate('document.querySelectorAll(".feature-availability--unavailable").length'), 0, 'RCA_NOT_FOUND is not capability-unavailable');
      await shot('ir08-rca-not-evaluated');
      await evaluate('document.querySelector("[data-testid=rca-run]").click()');
      await waitFor('document.querySelector("[data-testid=rca-run-result]")', 'run outcome');
      assert.equal(await store('evaluations'), 1);
      assert.match(await visibleText('[data-testid=rca-run-result]'), /Analysis revision 1 recorded\. Result: likely cause found\./);
      await waitFor('document.querySelector("[data-testid=rca-outcome]")?.dataset.rcaOutcome === "CONCLUDED"', 'concluded shown');
      const outcome = await visibleText('[data-testid=rca-outcome]');
      assert.match(outcome, /hypothesis/i);
      assert.match(await visibleText('[data-testid=rca-evidence-missing]'), /Collector for linux-app-01 \(fixture\) is not healthy/);
      assert.match(await visibleText('[data-testid=rca-next-checks]'), /not confirmed/);
      assert.match(await visibleText('[data-testid=service-impact-table]'), /Branch VPN \(fixture\)/);
      await shot('ir09-rca-concluded-with-missing-evidence');
    }],

    ['[incidents-rca] analysis feedback is recorded against the revision and rerun answers a new revision', async () => {
      await fixture('/rca-investigation-workspace', { incident: I[0] });
      await waitFor('document.querySelector("#rca-feedback-note")', 'feedback form');
      await evaluate('document.getElementById("rca-feedback-verdict-2").click()');
      await fill('#rca-feedback-note', 'Collector outage explains the alerts');
      await clickText('button', 'Record feedback');
      await waitFor('document.querySelector("[data-testid=rca-feedback-result]")', 'feedback outcome');
      assert.match(await visibleText('[data-testid=rca-feedback-result]'), /Feedback recorded for revision 1.*The analysis result itself is unchanged/s);
      const sent = await store('feedback[0]');
      assert.deepEqual(Object.keys(sent).sort(), ['note', 'reasonCode', 'verdict']);
      assert.equal(sent.note, 'Collector outage explains the alerts');
      await evaluate('document.querySelector("[data-testid=rca-run]").click()');
      await waitFor('document.querySelector("[data-testid=rca-run-result]")', 'rerun outcome');
      assert.equal(await store('reruns'), 1);
      assert.match(await visibleText('[data-testid=rca-run-result]'), /Analysis revision 2 recorded/);
      await tab('Timeline');
      await waitFor('document.querySelectorAll("[data-testid=rca-revisions] tbody tr").length === 2', 'two revisions');
      await clickText('[data-testid=rca-revisions] button', '1');
      await tab('Conclusion');
      await waitFor('document.querySelector("[data-testid=rca-older-revision]")', 'older revision banner');
      assert.match(await visibleText('[data-testid=rca-older-revision]'), /Showing revision 1; the latest is revision 2/);
    }],

    ['[incidents-rca] dependencies are an accessible table with names, provenance and freshness', async () => {
      await openDetail(I[0]);
      await tab('Topology');
      await waitFor('document.querySelector("[data-testid=topology-table]")', 'topology table');
      await waitFor('!document.querySelector("[data-testid=topology-table]").innerText.includes("Loading name")', 'entity names settled');
      const table = await visibleText('[data-testid=topology-table]');
      assert.match(table, /linux-app-01 \(fixture\)/);
      assert.match(table, /core-rtr-1 \(fixture\)/);
      assert.doesNotMatch(table, /DEPENDS_ON|UPSTREAM_OF/);
      assert.equal(await evaluate('document.querySelectorAll("[data-testid=topology-table] th[scope=col]").length > 3'), true);
      assert.ok(await evaluate('Boolean(document.querySelector("[data-testid=topology-table] caption"))'));
      await shot('ir10-detail-topology-table');
    }],

    ['[incidents-rca] business service impact separates redundancy loss from outage and labels other services', async () => {
      await fixture('/business-service-health');
      await waitFor('document.getElementById("service-health-reference")', 'service reference field');
      await fill('#service-health-reference', SERVICE);
      await clickText('button', 'Check impact');
      await waitFor('document.querySelector("[data-testid=service-impact-check] [data-testid=service-impact-table]")', 'impact table');
      const impact = await visibleText('[data-testid=service-impact-check]');
      assert.match(impact, /Payments \(fixture\)/);
      assert.match(impact, /Branch VPN \(fixture\)/);
      assert.doesNotMatch(impact, RAW);
      assert.doesNotMatch(impact, /\bDown\b/);
      await shot('ir11-service-impact');
      await fill('#service-health-reference', '018f0e0a-0000-7000-8000-00000000dfff');
      await clickText('button', 'Check impact');
      await waitFor('document.querySelector("[data-testid=service-impact-check] [data-testid=service-impact-empty]")', 'empty impact');
      assert.match(await visibleText('[data-testid=service-impact-check]'), /not a healthy result/);
    }],

    ['[incidents-rca] manual incident creation validates, confirms and reports the server result', async () => {
      await fixture('/incident-console');
      await waitFor('document.querySelector(".incident-rca__row-link")', 'incident rows');
      await clickText('button', 'New incident');
      await waitFor('document.getElementById("incident-create-title")', 'create dialog');
      await clickText('[data-testid=incident-create-dialog] button', 'Create incident');
      await waitFor('document.activeElement?.id === "incident-create-title"', 'focus on invalid title');
      assert.equal(await evaluate('document.getElementById("incident-create-title").getAttribute("aria-invalid")'), 'true');
      await fill('#incident-create-title', 'Customer reports slow checkout (fixture)');
      await fill('#incident-create-reason', 'Service desk call');
      await clickText('[data-testid=incident-create-dialog] button', 'Create incident');
      await waitFor('document.querySelector("[data-testid=incident-console-outcome]")', 'create outcome');
      assert.match(await visibleText('[data-testid=incident-console-outcome]'), /created as P2.*not yet analysed/s);
      assert.deepEqual(await store('creates[0]'), { title: 'Customer reports slow checkout (fixture)', priority: 'P2', linkedAlertIds: null, reason: 'Service desk call' });
      await waitFor('document.body.innerText.includes("Customer reports slow checkout (fixture)")', 'list refreshed');
    }],

    ['[incidents-rca] Flight Recorder Evidence tab shows PARTIAL window without inventing packet completeness', async () => {
      await openDetail(I[0]);
      await tab('Evidence');
      await waitFor('document.querySelector("[data-testid=flight-recorder-panel]")', 'flight recorder panel');
      assert.match(await evaluate('document.querySelector("[data-testid=flight-recorder-state]").innerText'), /PARTIAL/);
      assert.match(await evaluate('document.querySelector("[data-testid=flight-recorder-missing]").innerText'), /PACKET_EVIDENCE/);
      assert.equal(await evaluate('document.querySelector("[data-testid=flight-recorder-pinned]")'), null);
      await shot('ir14-flight-recorder-partial');
    }],

    ['[incidents-rca] Flight Recorder pin commit-then-lost-response stays unconfirmed and reconciles pinned readback', async () => {
      await openDetail(I[0], { mode: 'ifr-pin-lost' });
      await tab('Evidence');
      await waitFor('document.querySelector("[data-testid=flight-recorder-panel]")', 'flight recorder panel');
      assert.equal(await evaluate('document.querySelector("[data-testid=flight-recorder-pinned]")'), null);
      await evaluate(`(() => {
        const b = Array.from(document.querySelectorAll("[data-testid=flight-recorder-panel] button")).find((el) => /Pin evidence window/i.test(el.textContent));
        if (!b) throw new Error('pin button missing');
        b.click();
        return true;
      })()`);
      await waitFor('document.body.innerText.includes("Pin outcome is unconfirmed")', 'unconfirmed pin outcome');
      await waitFor('document.querySelector("[data-testid=flight-recorder-pinned]")', 'pinned readback after refresh');
      const panel = await evaluate('document.querySelector("[data-testid=flight-recorder-panel]")?.innerText ?? ""');
      assert.match(panel, /Pin outcome is unconfirmed/);
      assert.match(panel, /Refresh pinned windows before retrying/i);
      assert.doesNotMatch(panel, /Nothing was saved/);
      assert.match(await evaluate('document.querySelector("[data-testid=flight-recorder-pinned]").innerText'), /FLIGHT_RECORDER_PINNED/);
      assert.equal(await store('flightRecorderPins'), 1);
      assert.equal(await store('flightRecorderPinLost'), 1);
      // Second pin without waiting would create another durable window — fixture proves one lost response already committed once.
      await shot('ir15-flight-recorder-pin-lost');
    }],

    ['[incidents-rca] incident screens reflow at 320 CSS px with tables in named scroll regions', async () => {
      await send('Emulation.setDeviceMetricsOverride', { width: 320, height: 800, deviceScaleFactor: 1, mobile: false });
      try {
        await fixture('/incident-console');
        await waitFor('document.querySelector(".incident-rca__row-link")', 'incident rows');
        await fits('incident console');
        await openDetail(I[0]);
        await fits('incident detail');
        await openAction('resolve');
        await fits('resolve dialog');
        await pressKey('Escape', 27);
        await fixture('/rca-investigation-workspace', { incident: I[0] });
        await waitFor('document.querySelector("[data-testid=rca-outcome]")', 'rca outcome');
        await fits('rca conclusion');
        assert.ok(await evaluate('[...document.querySelectorAll(".incident-rca__table-scroll")].every((r) => r.getAttribute("role") === "region" && r.getAttribute("aria-label"))'));
        await shot('ir12-rca-320px');
      } finally {
        await send('Emulation.setDeviceMetricsOverride', { width: 1440, height: 1000, deviceScaleFactor: 1, mobile: false });
      }
    }],

    ['[incidents-rca] outcome, evidence and action text meet 4.5:1 contrast in both themes', async () => {
      for (const theme of ['dark', 'light']) {
        await fixture('/rca-investigation-workspace', { incident: I[0], theme });
        await waitFor('document.querySelector("[data-testid=rca-outcome] .incident-rca__outcome")', 'outcome');
        for (const selector of ['[data-testid=rca-outcome] .incident-rca__outcome', '[data-testid=rca-evidence-missing] li', '.incident-rca__breadcrumb a', '[data-testid=rca-hypotheses] td']) {
          const ratio = await contrastOf(selector);
          assert.ok(ratio >= 4.5, `${theme} ${selector} contrast ${ratio.toFixed(2)}:1`);
        }
        await openDetail(I[0], { theme });
        for (const selector of ['[data-testid=incident-actions] button', '[data-testid=incident-facts] dt']) {
          const ratio = await contrastOf(selector);
          assert.ok(ratio >= 4.5, `${theme} ${selector} contrast ${ratio.toFixed(2)}:1`);
        }
        if (theme === 'light') await shot('ir13-detail-light');
      }
    }],
  ];
};
