// [reporting] PDF/CSV operational reporting against the controlled reporting fixture.
const SHIMS = 'fixture-data,fixture-reporting,fixture-oi-status,fixture-session';
const T = '018f0e0a-0000-7000-8000-0000000000a1';
const R1 = '018f0e0a-0000-7000-8000-000000000101';
const NEW_RUN = '018f0e0a-0000-7000-8000-000000000199';

// Captures saves instead of letting Chrome download: records the anchor filename and the blob size only.
const CAPTURE_SAVES = `(() => {
  window.__saves = [];
  window.__revoked = 0;
  const create = URL.createObjectURL.bind(URL);
  URL.createObjectURL = (blob) => { window.__lastBlob = { size: blob.size, type: blob.type }; return create(blob); };
  const revoke = URL.revokeObjectURL.bind(URL);
  URL.revokeObjectURL = (u) => { window.__revoked += 1; return revoke(u); };
  HTMLAnchorElement.prototype.click = function () { window.__saves.push({ download: this.download, href: this.href, blob: window.__lastBlob }); };
  return true;
})()`;

export default ({ assert, open, waitFor, evaluate, text, clickText, fill, pressKey, shot, send, sleep, contrastOf }) => {
  const openReports = async (mode, theme) => {
    await open({ shims: SHIMS, route: '/reports', ...(mode ? { mode } : {}), ...(theme ? { theme } : {}) });
    await evaluate(CAPTURE_SAVES);
  };
  const waitWorkflow = () => waitFor('document.querySelector("[data-testid=reporting-workflow]") && document.querySelector("[data-report-id]")', 'report definitions');
  const openRunsTab = async () => {
    await clickText('[role=tab]', 'Runs and downloads');
    await waitFor('document.querySelector("[data-run-id]")', 'run rows');
  };
  const noStoredReportBytes = async () => {
    const stored = await evaluate('JSON.stringify([Object.entries(localStorage), Object.entries(sessionStorage)])');
    assert.doesNotMatch(stored, /%PDF|UNEVALUATED|amrudai-report-|section,item/);
  };

  return [
    ['[reporting] fixture reports are labelled, list definitions with customer labels and offer only PDF and CSV', async () => {
      await openReports();
      await waitWorkflow();
      const body = await text();
      assert.match(body, /Fixture — not live/);
      assert.match(body, /Weekly availability \(fixture\)/);
      assert.match(body, /Availability/);
      assert.doesNotMatch(await evaluate('document.querySelector("[aria-label=\'Reports table\']").innerText'), /RESPONSE_RESOLUTION|AVAILABILITY\b/);
      assert.equal(await evaluate('document.querySelector("[aria-label=\'Reports table\']").getAttribute("role")'), 'region');
      await clickText('button', 'New report');
      await waitFor('document.activeElement?.id === "reporting-definition-form-heading"', 'focus on form heading');
      const formats = await evaluate('[...document.querySelectorAll("input[name=reporting-definition-format]")].map((i) => i.value)');
      assert.deepEqual(formats, ['PDF', 'CSV']);
      const types = await evaluate('[...document.querySelectorAll("#reporting-definition-type option")].map((o) => o.textContent)');
      assert.equal(types.length, 8);
      assert.equal(types.some((t) => /^[A-Z_]+$/.test(t)), false, 'no raw enum codes as option labels');
      assert.equal(await evaluate('[...document.querySelectorAll(".reporting label")].some((l) => l.querySelector("input,select,textarea"))'), false, 'labels wrap only text');
      await shot('reporting-01-new-report-form');
    }],
    ['[reporting] create validates the name, then creates a CSV report and announces the server outcome', async () => {
      await openReports();
      await waitWorkflow();
      await clickText('button', 'New report');
      await waitFor('document.getElementById("reporting-definition-name")', 'form');
      await clickText('button', 'Create report');
      await waitFor('document.activeElement?.id === "reporting-definition-name"', 'focus on first invalid field');
      assert.equal(await evaluate('document.getElementById("reporting-definition-name").getAttribute("aria-invalid")'), 'true');
      const describedBy = await evaluate('document.getElementById("reporting-definition-name").getAttribute("aria-describedby")');
      assert.match(describedBy, /reporting-definition-name-error/);
      await fill('#reporting-definition-name', 'Monthly response (fixture)');
      await fill('#reporting-definition-type', 'RESPONSE_RESOLUTION');
      await evaluate('document.getElementById("reporting-definition-format-CSV").click()');
      await waitFor('document.querySelector("[data-testid=reporting-definition-site-pick-018f0e0a-0000-7000-8000-0000000000c8]")', 'site inventory pick');
      await evaluate('document.querySelector("[data-testid=reporting-definition-site-pick-018f0e0a-0000-7000-8000-0000000000c8]").click()');
      await waitFor('document.querySelector("#reporting-definition-site")?.value === "018f0e0a-0000-7000-8000-0000000000c8"', 'site id filled');
      await clickText('button', 'Create report');
      await waitFor('document.activeElement?.dataset?.testid === "reporting-definition-outcome"', 'focus on outcome');
      assert.match(await text(), /Report "Monthly response \(fixture\)" was created as a CSV/);
      const post = await evaluate('JSON.stringify(window.__reportingCalls.post[0].body)');
      assert.deepEqual(JSON.parse(post), {
        name: 'Monthly response (fixture)',
        type: 'RESPONSE_RESOLUTION',
        format: 'CSV',
        scope: { siteId: '018f0e0a-0000-7000-8000-0000000000c8' },
      });
    }],
    ['[reporting] run now completes synchronously, shows unevaluated MTTR as not evaluated and downloads a checksum-verified file', async () => {
      await openReports();
      await waitWorkflow();
      await clickText('button', 'Run now');
      await waitFor('document.activeElement?.id === "reporting-run-form-heading"', 'run form focused');
      await clickText('button', 'Run report');
      await waitFor('document.querySelector("[data-testid=reporting-run-detail]")?.dataset.runState === "SUCCEEDED"', 'terminal run detail');
      assert.equal(await evaluate('Boolean(document.querySelector("[data-testid=reporting-run-polling]"))'), false, 'no polling for an already-terminal run');
      const runGetsBefore = await evaluate('window.__reportingCalls.runGets');
      const mtta = await evaluate('document.querySelector("[data-quality-key=mttaSampleCount]")?.innerText');
      assert.match(mtta, /Not evaluated/);
      assert.doesNotMatch(mtta, /\d+\s*(min|minutes|h|hours|s\b)/);
      assert.equal(await evaluate('document.querySelector("[data-quality-key=mttaSampleCount]").dataset.unevaluated'), 'true');
      assert.match(await text(), /No estimate, baseline or savings figure is included/);
      await shot('reporting-02-run-succeeded');
      await clickText('[data-testid=reporting-run-detail] button', 'Download');
      await waitFor('document.activeElement?.dataset?.testid === "reporting-download-outcome"', 'download outcome focused');
      assert.match(await text(), /Report downloaded/);
      assert.match(await text(), /checksum matches/);
      const saves = await evaluate('window.__saves');
      assert.equal(saves.length, 1);
      assert.equal(saves[0].download, `amrudai-report-${NEW_RUN}.pdf`);
      assert.match(saves[0].href, /^blob:/);
      assert.equal(saves[0].blob.type, 'application/pdf');
      await sleep(50);
      assert.ok(await evaluate('window.__revoked') >= 1, 'blob URL revoked');
      assert.equal(await evaluate('document.querySelectorAll("a[href^=blob]").length'), 0, 'no lingering blob link');
      assert.equal(await evaluate(`window.__fixtureCalls.byPath["/api/v1/tenants/${T}/report-runs/${NEW_RUN}/artifact"]`), 1);
      assert.equal(await evaluate('window.__reportingCalls.runGets'), runGetsBefore);
      await noStoredReportBytes();
      await shot('reporting-03-downloaded');
    }],
    ['[reporting] a partial run explains missing evidence and availability as not evaluated, never a percentage', async () => {
      await openReports();
      await waitWorkflow();
      await openRunsTab();
      await clickText('.provisioning__row-link', 'Weekly availability (fixture)');
      await waitFor('document.activeElement?.id === "reporting-run-detail-heading"', 'detail heading focused');
      const detail = await evaluate('document.querySelector("[data-testid=reporting-run-detail]").innerText');
      assert.match(detail, /Ready, with missing evidence/);
      assert.match(detail, /marks those values as not evaluated instead of estimating them/);
      const availability = await evaluate('document.querySelector("[data-quality-key=availability]").innerText');
      assert.match(availability, /Not evaluated/);
      assert.doesNotMatch(availability, /\d+(\.\d+)?\s*%/);
      await shot('reporting-04-partial-run');
    }],
    ['[reporting] an expired artifact (410) says so and saves nothing', async () => {
      await openReports('expired');
      await waitWorkflow();
      await openRunsTab();
      await clickText(`[data-run-id="${R1}"] button`, 'Download');
      await waitFor('document.activeElement?.dataset?.testid === "reporting-download-outcome"', 'outcome focused');
      const body = await text();
      assert.match(body, /Report file has expired/);
      assert.match(body, /Run the report again to create a new file/);
      assert.equal((await evaluate('window.__saves')).length, 0);
      await shot('reporting-05-expired');
    }],
    ['[reporting] a checksum mismatch is reported and the file is not saved', async () => {
      await openReports('badsum');
      await waitWorkflow();
      await openRunsTab();
      await clickText(`[data-run-id="${R1}"] button`, 'Download');
      await waitFor('document.activeElement?.dataset?.testid === "reporting-download-outcome"', 'outcome focused');
      const body = await text();
      assert.match(body, /Download did not match its checksum/);
      assert.match(body, /so it was not saved/);
      assert.equal((await evaluate('window.__saves')).length, 0);
      assert.equal(await evaluate('window.__lastBlob ?? null'), null, 'no blob created');
      await noStoredReportBytes();
      await shot('reporting-06-checksum-mismatch');
    }],
    ['[reporting] 409 stale on save reloads the report and says nothing was applied', async () => {
      await openReports('stale');
      await waitWorkflow();
      await clickText('button', 'Edit');
      await waitFor('document.getElementById("reporting-definition-name")', 'edit form');
      assert.equal(await evaluate('document.getElementById("reporting-definition-type").disabled'), true, 'type is immutable');
      await fill('#reporting-definition-name', 'Renamed (fixture)');
      await clickText('button', 'Save changes');
      await waitFor('document.activeElement?.dataset?.testid === "reporting-definition-outcome"', 'outcome focused');
      const body = await text();
      assert.match(body, /Changed by someone else/);
      assert.match(body, /nothing was applied/);
      await waitFor('document.body.innerText.includes("changed elsewhere, fixture")', 'reloaded definition shown');
      assert.equal(await evaluate('Boolean(document.getElementById("reporting-definition-name"))'), false, 'form closed');
      const patch = await evaluate('window.__reportingCalls.patch[0]');
      assert.equal(patch.ifMatch, '"2"');
      assert.equal(patch.body.expectedVersion, 2);
      assert.deepEqual(Object.keys(patch.body).sort(), ['expectedVersion', 'name']);
      await shot('reporting-07-stale');
    }],
    ['[reporting] schedule cancel needs confirmation; Escape keeps it and returns focus; confirm shows the server outcome', async () => {
      await openReports();
      await waitWorkflow();
      await clickText('[role=tab]', 'Schedules');
      await waitFor('document.querySelector("[data-obligation-id]")', 'schedule rows');
      assert.match(await text(), /Saved schedules do not start runs yet/);
      await clickText('[data-obligation-id] button', 'Cancel schedule');
      await waitFor('document.activeElement?.id === "reporting-schedule-cancel-heading"', 'confirmation focused');
      assert.equal((await evaluate('window.__reportingCalls.transitions')).length, 0, 'nothing sent before confirmation');
      await shot('reporting-08-schedule-cancel-confirm');
      await pressKey('Escape', 27);
      await waitFor('!document.getElementById("reporting-schedule-cancel-heading")', 'confirmation closed');
      assert.match(await evaluate('document.activeElement?.textContent ?? ""'), /Cancel schedule/);
      assert.equal((await evaluate('window.__reportingCalls.transitions')).length, 0);
      await clickText('[data-obligation-id] button', 'Cancel schedule');
      await waitFor('document.getElementById("reporting-schedule-cancel-heading")', 'confirmation again');
      await clickText('[aria-labelledby=reporting-schedule-cancel-heading] button', 'Cancel schedule');
      await waitFor('document.activeElement?.dataset?.testid === "reporting-schedule-outcome"', 'outcome focused');
      assert.match(await text(), /is now cancelled/);
      const [call] = await evaluate('window.__reportingCalls.transitions');
      assert.deepEqual(call, { action: 'cancel', ifMatch: '"1"' });
      await waitFor('document.querySelector("[data-obligation-id]")?.dataset.state === "CANCELLED"', 'list reloaded');
    }],
    ['[reporting] 409 stale on pause reloads schedules and says nothing was applied', async () => {
      await openReports('stale');
      await waitWorkflow();
      await clickText('[role=tab]', 'Schedules');
      await waitFor('document.querySelector("[data-obligation-id]")', 'schedule rows');
      await clickText('[data-obligation-id] button', 'Pause');
      await waitFor('document.activeElement?.dataset?.testid === "reporting-schedule-outcome"', 'outcome focused');
      assert.match(await text(), /nothing was applied/);
      assert.equal(await evaluate('document.querySelector("[data-obligation-id]").dataset.state'), 'ACTIVE');
    }],
    ['[reporting] a queued run is polled with a bound until it finishes', async () => {
      await openReports('queued');
      await waitWorkflow();
      await clickText('button', 'Run now');
      await waitFor('document.getElementById("reporting-run-form-heading")', 'run form');
      await clickText('button', 'Run report');
      await waitFor('document.querySelector("[data-testid=reporting-run-polling]")', 'polling note');
      assert.match(await text(), /checks every 2 seconds for up to\s+60 seconds/);
      await waitFor('document.querySelector("[data-testid=reporting-run-detail]")?.dataset.runState === "SUCCEEDED"', 'terminal after polling', 9000);
      assert.equal(await evaluate('Boolean(document.querySelector("[data-testid=reporting-run-polling]"))'), false);
      const gets = await evaluate('window.__reportingCalls.runGets');
      assert.equal(gets, 2);
      await sleep(2500);
      assert.equal(await evaluate('window.__reportingCalls.runGets'), gets, 'no reads after a terminal state');
    }],
    ['[reporting] polling stops on close and on leaving the page', async () => {
      await openReports('stuck');
      await waitWorkflow();
      await clickText('button', 'Run now');
      await waitFor('document.getElementById("reporting-run-form-heading")', 'run form');
      await clickText('button', 'Run report');
      await waitFor('window.__reportingCalls.runGets >= 1', 'first poll', 5000);
      await shot('reporting-09-polling');
      await clickText('[data-testid=reporting-run-detail] button', 'Close');
      const afterClose = await evaluate('window.__reportingCalls.runGets');
      await sleep(4500);
      assert.equal(await evaluate('window.__reportingCalls.runGets'), afterClose, 'no reads after close');
      await evaluate(`(() => { [...document.querySelectorAll('.provisioning__row-link')].find((b) => b.closest('[data-run-id="${NEW_RUN}"]')).click(); return true; })()`);
      await waitFor('document.querySelector("[data-testid=reporting-run-polling]")', 'polling resumed');
      await waitFor(`window.__reportingCalls.runGets >= ${afterClose + 2}`, 'polled again', 5000);
      await evaluate('(() => { history.pushState({}, "", "/"); dispatchEvent(new PopStateEvent("popstate")); return true; })()');
      await waitFor('!document.querySelector("[data-testid=reporting-workflow]")', 'reporting unmounted');
      const afterLeave = await evaluate('window.__reportingCalls.runGets');
      await sleep(4500);
      assert.equal(await evaluate('window.__reportingCalls.runGets'), afterLeave, 'no reads after unmount');
    }],
    ['[reporting] run cancel needs confirmation and shows the Core outcome', async () => {
      await openReports('stuck');
      await waitWorkflow();
      await clickText('button', 'Run now');
      await waitFor('document.getElementById("reporting-run-form-heading")', 'run form');
      await clickText('button', 'Run report');
      await waitFor('document.querySelector("[data-testid=reporting-run-detail]")?.dataset.runState === "RUNNING"', 'running', 5000);
      await clickText('[data-testid=reporting-run-detail] button', 'Cancel run');
      await waitFor('document.activeElement?.id === "reporting-run-cancel-heading"', 'confirmation focused');
      assert.equal((await evaluate('window.__reportingCalls.cancels')).length, 0);
      await fill('#reporting-run-cancel-reason', 'Wrong period (fixture)');
      await clickText('[aria-labelledby=reporting-run-cancel-heading] button', 'Cancel run');
      await waitFor('document.activeElement?.dataset?.testid === "reporting-run-outcome"', 'outcome focused');
      assert.match(await text(), /The run was cancelled by the Core/);
      const [call] = await evaluate('window.__reportingCalls.cancels');
      assert.equal(call.body.reason, 'Wrong period (fixture)');
      assert.equal(call.ifMatch, `"${call.body.expectedVersion}"`);
      await waitFor('document.querySelector("[data-testid=reporting-run-detail]")?.dataset.runState === "CANCELLED"', 'cancelled');
    }],
    ['[reporting] when the Core does not expose reporting (404) the shared unavailable notice is shown, not an empty list', async () => {
      await openReports('reports404');
      await waitFor('document.querySelector("[data-testid=reporting-unavailable]")', 'unavailable notice');
      const body = await text();
      assert.match(body, /Reporting/);
      assert.match(body, /not be enabled on this Core yet, or your account may not be permitted/);
      assert.doesNotMatch(body, /No reports yet/);
      assert.equal(await evaluate('Boolean(document.querySelector("[data-report-id]"))'), false);
      await shot('reporting-10-unavailable');
    }],
    ['[reporting] reflows at 320 CSS px without horizontal page scroll', async () => {
      await send('Emulation.setDeviceMetricsOverride', { width: 320, height: 800, deviceScaleFactor: 1, mobile: false });
      try {
        await openReports();
        await waitWorkflow();
        const fits = async (where) => {
          const [scroll, client] = await evaluate('[document.documentElement.scrollWidth, document.documentElement.clientWidth]');
          assert.ok(scroll <= client + 1, `${where}: page ${scroll}px wide in a ${client}px viewport`);
        };
        await fits('reports list');
        await clickText('button', 'New report');
        await waitFor('document.getElementById("reporting-definition-name")', 'form');
        await fits('report form');
        await openRunsTab();
        await clickText('.provisioning__row-link', 'Weekly availability (fixture)');
        await waitFor('document.querySelector("[data-testid=reporting-run-quality]")', 'run detail');
        await fits('run detail');
        await clickText('[role=tab]', 'Schedules');
        await waitFor('document.querySelector("[data-obligation-id]")', 'schedules');
        await fits('schedules');
      } finally {
        await send('Emulation.setDeviceMetricsOverride', { width: 1440, height: 1000, deviceScaleFactor: 1, mobile: false });
      }
    }],
    ['[reporting] reporting text meets 4.5:1 contrast in dark and light themes', async () => {
      for (const theme of ['dark', 'light']) {
        await openReports(undefined, theme);
        await waitWorkflow();
        for (const selector of ['#reporting-definition-list-heading', '.reporting .provisioning__hint', '[aria-label="Reports table"] td', '[role=tab][aria-selected=true]']) {
          const ratio = await contrastOf(selector);
          assert.ok(ratio >= 4.5, `${theme} ${selector}: ${ratio.toFixed(2)}`);
        }
        await openRunsTab();
        await clickText('.provisioning__row-link', 'Weekly availability (fixture)');
        await waitFor('document.querySelector("[data-testid=reporting-run-note]")', 'run note');
        for (const selector of ['[data-testid=reporting-run-note]', '[data-quality-key=availability] dd', '[data-quality-key=availability] dt']) {
          const ratio = await contrastOf(selector);
          assert.ok(ratio >= 4.5, `${theme} ${selector}: ${ratio.toFixed(2)}`);
        }
        await shot(`reporting-11-run-detail-${theme}`);
      }
    }],

    ['[reporting] pipeline status shows idle counters and runs a lease-fenced cycle', async () => {
      await openReports();
      await waitWorkflow();
      await clickText('[role=tab]', 'Pipeline status');
      await waitFor('document.querySelector("[data-testid=oi-status-panel]")', 'pipeline panel');
      assert.match(await evaluate('document.querySelector("[data-testid=oi-last-status]").innerText'), /Idle/);
      assert.match(await evaluate('document.querySelector("[data-testid=oi-lease]").innerText'), /Free/);
      assert.match(await text(), /not success/i);
      await clickText('button', 'Run evaluation now');
      await waitFor('document.activeElement?.id === "oi-run-confirm-heading"', 'confirm focused');
      await pressKey('Escape', 27);
      await waitFor('document.activeElement?.textContent === "Run evaluation now"', 'focus back');
      await clickText('button', 'Run evaluation now');
      await clickText('button', 'Confirm run');
      await waitFor('document.querySelector("[data-testid=oi-outcome]")', 'cycle outcome');
      assert.match(await evaluate('document.querySelector("[data-testid=oi-outcome]").innerText'), /succeeded|policies evaluated 2/i);
      assert.match(await evaluate('document.querySelector("[data-testid=oi-last-status]").innerText'), /succeeded/i);
      const runs = await evaluate('JSON.stringify(window.__oiCalls?.runs || [])');
      assert.match(runs, /bypass.:true/);
      await shot('reporting-12-pipeline-status');
    }],

    ['[reporting] pipeline status 404 shows unavailable without inventing counters', async () => {
      await openReports('oi404');
      await waitWorkflow();
      await clickText('[role=tab]', 'Pipeline status');
      await waitFor('document.querySelector("[data-testid=oi-status-unavailable]")', 'unavailable');
      assert.doesNotMatch(await text(), /Policies evaluated\s+[1-9]/);
      await shot('reporting-13-pipeline-unavailable');
    }],

    ['[reporting] pipeline run while lease held reports nothing started', async () => {
      await openReports('oilease');
      await waitWorkflow();
      await clickText('[role=tab]', 'Pipeline status');
      await waitFor('document.querySelector("[data-testid=oi-status-panel]")', 'pipeline panel');
      assert.match(await evaluate('document.querySelector("[data-testid=oi-lease]").innerText'), /Held/);
      assert.equal(
        await evaluate('document.querySelector("[data-testid=oi-status-panel] button.button--primary")?.disabled === true'),
        true,
      );
      assert.match(await evaluate('document.querySelector("[data-testid=oi-status-panel]").innerText'), /disabled while a lease is held/i);
      await shot('reporting-14-pipeline-lease');
    }],

    ['[reporting] pipeline PARTIAL cycle is not celebrated as unqualified success', async () => {
      await openReports('oipartial');
      await waitWorkflow();
      await clickText('[role=tab]', 'Pipeline status');
      await waitFor('document.querySelector("[data-testid=oi-status-panel]")', 'pipeline panel');
      await clickText('button', 'Run evaluation now');
      await clickText('button', 'Confirm run');
      await waitFor('document.querySelector("[data-testid=oi-outcome]")', 'partial outcome');
      const outcome = await evaluate('document.querySelector("[data-testid=oi-outcome]").innerText');
      assert.match(outcome, /partial/i);
      assert.match(outcome, /not an unqualified success/i);
      assert.equal(
        await evaluate('document.querySelector("[data-testid=oi-outcome]").classList.contains("provisioning__outcome--error")'),
        true,
      );
      await shot('reporting-15-pipeline-partial');
    }],

    ['[reporting] value summary shows sample and eligible cohort counts beside means', async () => {
      await openReports();
      await waitWorkflow();
      await clickText('[role=tab]', 'Pipeline status');
      await waitFor('document.querySelector("[data-testid=oi-value-alert-mtta]")', 'value MTTA');
      const mtta = await evaluate('document.querySelector("[data-testid=oi-value-alert-mtta]").innerText');
      assert.match(mtta, /3 samples \/ 10 eligible/);
      assert.match(mtta, /partial cohort/i);
      assert.match(await evaluate('document.querySelector("[data-testid=oi-value-summary]").innerText'), /fixture-cohort-v1|PARTIAL/i);
      assert.doesNotMatch(await evaluate('document.querySelector("[data-testid=oi-value-summary]").innerText'), /saved \$|causal %/i);
      await shot('reporting-16-value-partial-cohort');
    }],

    ['[reporting] value summary marks insufficient cohort when sample count is zero', async () => {
      await openReports('oivalueempty');
      await waitWorkflow();
      await clickText('[role=tab]', 'Pipeline status');
      await waitFor('document.querySelector("[data-testid=oi-value-alert-mtta]")', 'empty cohort MTTA');
      const mtta = await evaluate('document.querySelector("[data-testid=oi-value-alert-mtta]").innerText');
      assert.match(mtta, /Not evaluated/);
      assert.match(mtta, /0 samples \/ 10 eligible/);
      assert.match(mtta, /insufficient cohort/i);
      await shot('reporting-17-value-empty-cohort');
    }],

    ['[reporting] value summary marks one-sample partial cohort explicitly', async () => {
      await openReports('oivalueone');
      await waitWorkflow();
      await clickText('[role=tab]', 'Pipeline status');
      await waitFor('document.querySelector("[data-testid=oi-value-alert-mtta]")', 'one-sample MTTA');
      const mtta = await evaluate('document.querySelector("[data-testid=oi-value-alert-mtta]").innerText');
      assert.match(mtta, /1 sample \/ 10 eligible/);
      assert.match(mtta, /partial cohort/i);
      await shot('reporting-18-value-one-sample');
    }],

    ['[reporting] revoke stored artifact then download reports expired and saves nothing', async () => {
      await openReports();
      await waitWorkflow();
      await openRunsTab();
      await clickText('.provisioning__row-link', 'Weekly availability (fixture)');
      await waitFor('document.querySelector("[data-testid=reporting-revoke]")', 'revoke control');
      await clickText('button', 'Revoke file…');
      await waitFor('document.activeElement?.id === "reporting-run-revoke-heading"', 'revoke confirm focused');
      await pressKey('Escape', 27);
      await waitFor('document.activeElement?.dataset?.testid === "reporting-revoke"', 'focus back on revoke');
      await clickText('button', 'Revoke file…');
      await clickText('button', 'Confirm revoke');
      await waitFor('document.querySelector("[data-testid=reporting-revoke-outcome]")', 'revoke outcome');
      assert.match(await evaluate('document.querySelector("[data-testid=reporting-revoke-outcome]").innerText'), /revoked/i);
      await clickText('button', 'Download');
      await waitFor('document.querySelector("[data-testid=reporting-download-outcome]")', 'download after revoke');
      assert.match(await evaluate('document.querySelector("[data-testid=reporting-download-outcome]").innerText'), /expired|no longer available/i);
      assert.equal(await evaluate('(window.__saves || []).length'), 0);
      await shot('reporting-16-artifact-revoke');
    }],
  ];
};
