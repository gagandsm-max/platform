// [monitoring-assignment] Sensor recurring assignments in the Provisioning "Recurring monitoring" tab,
// against the CONTROLLED FIXTURE fixture-monitoring-assignment.js (Core b9ebf393 DTO shapes).
const E = ['018f0e0a-0000-7000-8000-0000000000e1', '018f0e0a-0000-7000-8000-0000000000e2', '018f0e0a-0000-7000-8000-0000000000e3'];
const ORPHAN = '018f0e0a-0000-7000-8000-0000000000e9';
const SHIMS = 'fixture-data,fixture-monitoring-assignment,fixture-session';

export default (h) => {
  const { assert, open, waitFor, evaluate, clickText, fill, pressKey, shot, send, contrastOf } = h;
  const PANEL = '#provisioning-panel-recurring';

  const openTab = async (extra = {}) => {
    await open({ shims: SHIMS, route: '/provisioning', ...extra });
    await waitFor('document.querySelector("[role=tab][aria-selected=true]")', 'tabs');
    await clickText('[role=tab]', 'Recurring monitoring');
    await waitFor('document.getElementById("recurring-sensor-id")', 'sensor field');
  };
  const loadSensor = async (id) => {
    await fill('#recurring-sensor-id', id);
    await clickText(`${PANEL} button`, 'Load assignments');
  };
  const waitLoaded = (id) => waitFor(`document.getElementById("recurring-assignments-heading")?.textContent.includes(${JSON.stringify(id)})`, `assignments for ${id}`);
  const rowButton = (assignmentId, label) => evaluate(`(() => {
    const row = document.querySelector('tr[data-assignment-id=${JSON.stringify(assignmentId)}]');
    const b = row && [...row.querySelectorAll('button')].find((x) => x.textContent.startsWith(${JSON.stringify(label)}));
    if (!b) throw new Error('no ${label} for ${assignmentId}');
    b.click();
    return true;
  })()`);
  const changes = () => evaluate('document.querySelector("[data-testid=recurring-changes]").textContent');
  const puts = () => evaluate('globalThis.__fixtureCalls.recurring?.puts ?? []');
  const fillIcmp = async (entityId, target) => {
    await waitFor(`document.querySelector('#recurring-field-entity option[value="${entityId}"]')`, 'device options');
    await fill('#recurring-field-entity', entityId);
    await fill('#recurring-field-monitorDefinitionId', 'fixture-icmp-liveness');
    await fill('#recurring-field-target', target);
  };
  const reviewAndSave = async (buttonText) => {
    await clickText(`${PANEL} button`, 'Review and save');
    await waitFor('document.activeElement?.id === "recurring-confirm-heading"', 'focus on confirmation');
    await clickText('[data-testid=recurring-confirm] button', buttonText);
  };

  return [
    ['[monitoring-assignment] Sensor suggestions come from credential profiles; sync state, names and the blocked boundary are truthful', async () => {
      await openTab();
      await waitFor('document.querySelector("[data-testid=recurring-sensor-inventory-ready]")', 'sensor inventory ready');
      assert.equal(await evaluate('document.querySelector("[data-testid=recurring-sensor-results]") !== null'), true, 'authorized Sensor inventory is listed');
      assert.match(await evaluate('document.querySelector("[data-testid=recurring-sensor-inventory-ready]").textContent'), /ACTIVE Sensor|authorized inventory|Role capabilities|enrolled compatibility/);
      assert.equal(await evaluate('document.querySelector("[data-testid=recurring-sensor-pick-fixture-sensor-1]") !== null'), true);
      await waitFor(`[...document.querySelectorAll("${PANEL} button")].some((b) => b.textContent === "fixture-sensor-2")`, 'credential-profile suggestions');
      const hint = await evaluate('document.getElementById("recurring-suggestions-hint").textContent');
      assert.match(hint, /credential profiles/);
      assert.match(hint, /authorized inventory/);
      const blocked = `${PANEL} .feature-availability--blocked`;
      assert.match(await evaluate(`document.querySelector("${blocked} .feature-availability__title").textContent`), /Recurring collection is not running yet/);
      assert.match(await evaluate(`document.querySelector("${PANEL} .feature-availability--pending").textContent`), /PENDING_PREFLIGHT/);
      await clickText('[data-testid=recurring-sensor-pick-fixture-sensor-1]', 'fixture-sensor-1');
      await waitLoaded('fixture-sensor-1');
      await waitFor('document.activeElement?.id === "recurring-assignments-heading"', 'focus on assignments heading');
      await waitFor(`document.querySelector(${JSON.stringify(blocked + ' .feature-availability__code')})?.textContent.includes("CORE_LEASE_REQUIRED")`, 'live admission state disclosed');
      assert.match(await evaluate(`document.querySelector(${JSON.stringify(blocked)}).innerText`), /Unexpired leases/);
      assert.equal(await evaluate('document.querySelector("[data-testid=recurring-sync]").dataset.syncState'), 'pending-apply');
      assert.equal(await evaluate('document.querySelector("[data-testid=recurring-sync-pill]").classList.contains("status-pill--ready")'), false);
      assert.equal(await evaluate('document.querySelector("[data-testid=recurring-sync-pill]").classList.contains("status-pill--pending")'), true);
      const sync = await evaluate('document.querySelector("[data-testid=recurring-sync]").innerText');
      assert.match(sync, /Waiting for the Sensor to apply/);
      assert.match(sync, /Version 3 is saved\. The Sensor last applied version 2/);
      assert.match(sync, /does not mean values are being collected/);
      await waitFor('document.querySelector("tr[data-assignment-id=fixture-icmp-1]")?.innerText.includes("edge-sw-1 (fixture)")', 'ICMP device name');
      await waitFor('document.querySelector("tr[data-assignment-id=fixture-snmp-1]")?.innerText.includes("core-rtr-1 (fixture)")', 'SNMP device name');
      await waitFor('document.querySelector("tr[data-assignment-id=fixture-icmp-orphan]")?.innerText.includes("Device not found or not visible")', 'unresolved device');
      assert.match(await evaluate('document.querySelector("tr[data-assignment-id=fixture-icmp-orphan]").innerText'), new RegExp(ORPHAN));
      assert.match(await evaluate('document.querySelector("tr[data-assignment-id=fixture-snmp-1]").innerText'), /Core SNMPv3 \(fixture\)/);
      const table = await evaluate('document.querySelector("[data-testid=recurring-table]").innerText');
      assert.doesNotMatch(table, /active|monitored|collect|running/i, 'saved assignments are not presented as monitoring');
      assert.doesNotMatch(await evaluate(`document.querySelector("${PANEL}").innerText`), /\bActive\b|\bMonitored\b/);
      await shot('ma01-loaded-pending-apply');
    }],

    ['[monitoring-assignment] invalid and unknown Sensor IDs are field errors with focus, not empty data', async () => {
      await openTab();
      await loadSensor('-bad id');
      await waitFor('document.activeElement?.id === "recurring-sensor-id"', 'focus on Sensor ID');
      assert.equal(await evaluate('document.activeElement.getAttribute("aria-invalid")'), 'true');
      assert.match(await evaluate('document.getElementById("recurring-sensor-id-error").textContent'), /letters, digits/);
      assert.match(await evaluate('document.activeElement.getAttribute("aria-describedby")'), /recurring-sensor-id-error/);
      // Inventory GET may already have populated __fixtureCalls.recurring; invalid IDs must not PUT or load assignments.
      assert.equal(await evaluate('(globalThis.__fixtureCalls.recurring?.puts ?? []).length'), 0, 'no PUT for an invalid ID');
      assert.equal(await evaluate('document.getElementById("recurring-assignments-heading") === null'), true, 'assignments not loaded for invalid ID');
      await loadSensor('no-such-sensor');
      await waitFor('document.getElementById("recurring-sensor-id-error")?.textContent.includes("No Sensor with this ID")', 'unknown Sensor');
      await waitFor('document.activeElement?.id === "recurring-sensor-id"', 'focus back on Sensor ID');
      assert.equal(await evaluate(`document.querySelectorAll("${PANEL} .page-state--empty, ${PANEL} [data-testid=recurring-table]").length`), 0);
    }],

    ['[monitoring-assignment] add, edit and remove build a complete replacement; removals are confirmed and Escape cancels', async () => {
      await openTab();
      await loadSensor('fixture-sensor-1');
      await waitLoaded('fixture-sensor-1');
      await clickText(`${PANEL} button`, 'Add ICMP assignment');
      await waitFor('document.activeElement?.id === "recurring-form-heading"', 'focus on form heading');
      await clickText('[data-testid=recurring-form] button', 'Add to unsaved list');
      await waitFor('document.activeElement?.id === "recurring-field-entity"', 'focus on first invalid field');
      assert.equal(await evaluate('document.activeElement.getAttribute("aria-invalid")'), 'true');
      assert.match(await evaluate('document.getElementById(document.activeElement.getAttribute("aria-describedby").split(" ").pop()).textContent'), /Choose the device/);
      assert.equal(await evaluate('document.querySelector("label[for=recurring-field-cadenceMs]").textContent'), 'Interval (ms, required)');
      await fillIcmp(E[2], '192.0.2.12');
      await fill('#recurring-field-cadenceMs', '999');
      await clickText('[data-testid=recurring-form] button', 'Add to unsaved list');
      await waitFor('document.activeElement?.id === "recurring-field-cadenceMs"', 'interval bound error focused');
      assert.match(await evaluate('document.getElementById("recurring-field-cadenceMs-error").textContent'), /1,000–86,400,000 ms/);
      await fill('#recurring-field-cadenceMs', '60000');
      await clickText('[data-testid=recurring-form] button', 'Add to unsaved list');
      await waitFor('document.activeElement?.dataset?.testid === "recurring-changes"', 'focus on unsaved summary');
      assert.match(await changes(), /1 new, 0 changed, 0 to remove/);

      await rowButton('fixture-snmp-1', 'Edit');
      await waitFor('document.getElementById("recurring-field-cadenceMs")?.value === "300000"', 'SNMP form prefilled');
      assert.equal(await evaluate('document.getElementById("recurring-field-credentialProfileRef").value'), '018f0e0a-0000-7000-8000-0000000000f1');
      await pressKey('Escape', 27);
      await waitFor('!document.querySelector("[data-testid=recurring-form]")', 'Escape closes the form');
      assert.match(await evaluate('document.activeElement?.textContent ?? ""'), /^Edit/);
      await rowButton('fixture-snmp-1', 'Edit');
      await waitFor('document.getElementById("recurring-field-cadenceMs")', 'SNMP form');
      await fill('#recurring-field-cadenceMs', '600000');
      await clickText('[data-testid=recurring-form] button', 'Update unsaved list');
      await waitFor('document.activeElement?.dataset?.testid === "recurring-changes"', 'summary after edit');
      await rowButton('fixture-icmp-orphan', 'Remove');
      assert.match(await changes(), /1 new, 1 changed, 1 to remove/);
      assert.equal(await evaluate('document.querySelector("tr[data-assignment-id=fixture-icmp-orphan]").dataset.status'), 'removing');

      await clickText(`${PANEL} button`, 'Review and save');
      await waitFor('document.activeElement?.id === "recurring-confirm-heading"', 'focus on confirmation');
      const confirmText = await evaluate('document.querySelector("[data-testid=recurring-confirm]").innerText');
      assert.match(confirmText, /replaces this Sensor’s complete assignment list with the 3 assignment\(s\)/);
      assert.match(await evaluate('document.querySelector("[data-testid=recurring-confirm-removed]").innerText'), /fixture-icmp-orphan/);
      await shot('ma02-confirm-replace-with-removal');
      await pressKey('Escape', 27);
      await waitFor('!document.querySelector("[data-testid=recurring-confirm]")', 'Escape cancels');
      assert.match(await evaluate('document.activeElement?.textContent ?? ""'), /Review and save/);
      assert.deepEqual(await puts(), [], 'cancel sends nothing');

      await reviewAndSave('Save and remove');
      await waitFor('document.activeElement?.dataset?.testid === "recurring-outcome"', 'focus on outcome');
      const outcome = await evaluate('document.querySelector("[data-testid=recurring-outcome]").innerText');
      assert.match(outcome, /Assignments saved/);
      assert.match(outcome, /still not running/);
      const [put] = await puts();
      assert.equal(put.body.expectedGeneration, 3);
      assert.deepEqual(Object.keys(put.body).sort(), ['assignments', 'expectedGeneration']);
      const ids = put.body.assignments.map((a) => a.assignmentId);
      assert.equal(ids.length, 3);
      assert.ok(!ids.includes('fixture-icmp-orphan'));
      const added = put.body.assignments.find((a) => a.entityId === E[2]);
      assert.equal(added.protocol, 'ICMP');
      assert.equal(added.credentialProfileRef, undefined);
      assert.equal(added.snmp, undefined);
      assert.deepEqual(added.icmp, { target: '192.0.2.12', ipVersion: 4, samples: 3, timeoutMs: 1000 });
      assert.equal(put.body.assignments.find((a) => a.assignmentId === 'fixture-snmp-1').cadenceMs, 600000);
      assert.ok(put.body.assignments.every((a) => a.executionClass === 'NETWORK_POLL'));
      assert.equal(await evaluate('document.querySelector("[data-testid=recurring-sync]").dataset.syncState'), 'pending-apply');
      assert.match(await changes(), /No unsaved changes/);
      await shot('ma03-saved');
    }],

    ['[monitoring-assignment] SNMP explains when no active credential profile allows the Sensor', async () => {
      await openTab();
      await loadSensor('fixture-sensor-2');
      await waitLoaded('fixture-sensor-2');
      assert.equal(await evaluate('document.querySelector("[data-testid=recurring-sync]").dataset.syncState'), 'nothing-saved');
      assert.match(await evaluate('document.querySelector("[data-testid=recurring-sync]").innerText'), /No assignments saved yet/);
      await clickText(`${PANEL} button`, 'Add SNMP assignment');
      await waitFor('document.getElementById("recurring-credential-none")', 'no-profile explanation');
      assert.match(await evaluate('document.getElementById("recurring-credential-none").textContent'), /revoked/);
      assert.equal(await evaluate('document.getElementById("recurring-field-credentialProfileRef").options.length'), 1);
      assert.match(await evaluate('document.getElementById("recurring-field-credentialProfileRef").getAttribute("aria-describedby")'), /recurring-credential-none/);
      await shot('ma04-snmp-no-eligible-profile');
    }],

    ['[monitoring-assignment] INFRASTRUCTURE Sensor warns when ICMP/SNMP is outside enrolled capabilities', async () => {
      await openTab();
      await clickText('[data-testid=recurring-sensor-pick-fixture-sensor-2]', 'fixture-sensor-2');
      await waitLoaded('fixture-sensor-2');
      await waitFor('document.querySelector("[data-testid=recurring-sensor-compat]")', 'compat summary');
      assert.match(await evaluate('document.querySelector("[data-testid=recurring-sensor-compat]").textContent'), /SSH|WINRM|INFRA/);
      assert.doesNotMatch(await evaluate('document.querySelector("[data-testid=recurring-sensor-compat]").textContent'), /\bICMP\b|\bSNMP\b/);
      await clickText(`${PANEL} button`, 'Add ICMP assignment');
      await waitFor('document.querySelector("[data-testid=recurring-protocol-compat]")', 'ICMP protocol mismatch');
      assert.match(await evaluate('document.querySelector("[data-testid=recurring-protocol-compat]").textContent'), /do not include ICMP/);
      assert.match(await evaluate('document.querySelector("[data-testid=recurring-protocol-compat]").textContent'), /ERR_RECURRING_PROTOCOL_NOT_ALLOWED/);
      assert.equal(await evaluate('document.getElementById("recurring-field-protocol").getAttribute("aria-describedby")'), 'recurring-protocol-compat');
      await pressKey('Escape', 27);
      await waitFor('!document.querySelector("[data-testid=recurring-form]")', 'ICMP form closed');
      await clickText(`${PANEL} button`, 'Add SNMP assignment');
      await waitFor('document.querySelector("[data-testid=recurring-protocol-compat]")', 'SNMP protocol mismatch');
      assert.match(await evaluate('document.querySelector("[data-testid=recurring-protocol-compat]").textContent'), /do not include SNMP/);
      await shot('ma04b-protocol-compat-false');
    }],

    ['[monitoring-assignment] typed Sensor ID uses getSensor when inventory is empty for protocol-compat', async () => {
      await openTab({ mode: 'ma-sensors-empty' });
      await waitFor('document.querySelector("[data-testid=recurring-sensor-inventory-empty]")', 'empty inventory');
      assert.equal(await evaluate('document.querySelector("[data-testid=recurring-sensor-results]")'), null);
      await loadSensor('fixture-sensor-2');
      await waitLoaded('fixture-sensor-2');
      await waitFor('document.querySelector("[data-testid=recurring-sensor-compat]")', 'detail-driven compat');
      await clickText(`${PANEL} button`, 'Add ICMP assignment');
      await waitFor('document.querySelector("[data-testid=recurring-protocol-compat]")', 'typed-ID protocol mismatch');
      assert.match(await evaluate('document.querySelector("[data-testid=recurring-protocol-compat]").textContent'), /do not include ICMP/);
      await shot('ma04c-typed-getsensor-protocol-compat');
    }],

    ['[monitoring-assignment] a generation conflict saves nothing, reloads and keeps unsaved edits for re-apply', async () => {
      await openTab({ mode: 'ma-conflict' });
      await loadSensor('fixture-sensor-1');
      await waitLoaded('fixture-sensor-1');
      await rowButton('fixture-icmp-1', 'Edit');
      await waitFor('document.getElementById("recurring-field-cadenceMs")', 'form');
      await fill('#recurring-field-cadenceMs', '120000');
      await clickText('[data-testid=recurring-form] button', 'Update unsaved list');
      await reviewAndSave('Save assignments');
      await waitFor('document.activeElement?.dataset?.testid === "recurring-outcome"', 'focus on outcome');
      const outcome = await evaluate('document.querySelector("[data-testid=recurring-outcome]").innerText');
      assert.match(outcome, /Nothing was saved/);
      assert.match(outcome, /unsaved changes were kept/);
      await waitFor('document.querySelector("tr[data-assignment-id=fixture-icmp-other]")', 'assignment saved elsewhere appears');
      assert.equal(await evaluate('document.querySelector("tr[data-assignment-id=fixture-icmp-other]").dataset.status'), 'saved');
      assert.equal(await evaluate('document.querySelector("tr[data-assignment-id=fixture-icmp-1]").dataset.status'), 'changed');
      assert.match(await evaluate('document.querySelector("tr[data-assignment-id=fixture-icmp-1]").innerText'), /Every 2 min/);
      assert.match(await changes(), /0 new, 1 changed, 0 to remove/);
      await shot('ma05-conflict-edits-kept');
      await reviewAndSave('Save assignments');
      await waitFor('document.querySelector("[data-testid=recurring-outcome]")?.innerText.includes("Assignments saved")', 'second save succeeds');
      const [first, second] = await puts();
      assert.equal(first.body.expectedGeneration, 3);
      assert.equal(second.body.expectedGeneration, 4);
      assert.ok(second.body.assignments.some((a) => a.assignmentId === 'fixture-icmp-other'), 'the other change is not silently removed');
      assert.equal(second.body.assignments.find((a) => a.assignmentId === 'fixture-icmp-1').cadenceMs, 120000);
    }],

    ['[monitoring-assignment] a 403 target rejection opens the row and focuses the target field', async () => {
      await openTab({ mode: 'ma-403' });
      await loadSensor('fixture-sensor-1');
      await waitLoaded('fixture-sensor-1');
      await clickText(`${PANEL} button`, 'Add ICMP assignment');
      await fillIcmp(E[2], '192.0.2.12');
      await clickText('[data-testid=recurring-form] button', 'Add to unsaved list');
      await reviewAndSave('Save assignments');
      await waitFor('document.activeElement?.id === "recurring-field-target"', 'focus on target field');
      assert.equal(await evaluate('document.activeElement.getAttribute("aria-invalid")'), 'true');
      assert.match(await evaluate('document.getElementById("recurring-field-target-error").textContent'), /primary management address/);
      assert.match(await evaluate('document.querySelector("[data-testid=recurring-outcome]").innerText'), /Nothing was saved/);
      assert.match(await changes(), /1 new/);
      await shot('ma06-403-target-field');
    }],

    ['[monitoring-assignment] a 403 entity-scope rejection names the device row and focuses the device field', async () => {
      await openTab({ mode: 'ma-scope' });
      await loadSensor('fixture-sensor-1');
      await waitLoaded('fixture-sensor-1');
      await clickText(`${PANEL} button`, 'Add ICMP assignment');
      await fillIcmp(E[2], '192.0.2.12');
      await clickText('[data-testid=recurring-form] button', 'Add to unsaved list');
      await rowButton('fixture-icmp-1', 'Edit');
      await waitFor('document.getElementById("recurring-field-cadenceMs")', 'form');
      await fill('#recurring-field-cadenceMs', '120000');
      await clickText('[data-testid=recurring-form] button', 'Update unsaved list');
      await reviewAndSave('Save assignments');
      await waitFor('document.activeElement?.id === "recurring-field-entity"', 'focus on device field');
      assert.equal(await evaluate('document.getElementById("recurring-field-entity").value'), E[2]);
      assert.match(await evaluate('document.getElementById("recurring-field-entity-error").textContent'), /not permitted to monitor this device/);
    }],

    ['[monitoring-assignment] a concealed 404 shows the capability as unavailable, never an empty list', async () => {
      await openTab({ mode: 'ma-404' });
      await loadSensor('fixture-sensor-1');
      await waitFor('document.querySelector("[data-testid=recurring-read-failure] .feature-availability--unavailable")', 'unavailable notice');
      assert.match(await evaluate('document.querySelector("[data-testid=recurring-read-failure]").innerText'), /not available here[\s\S]*not be enabled on this Core yet, or your account may not be permitted/);
      assert.equal(await evaluate(`document.querySelectorAll("${PANEL} .page-state--empty, ${PANEL} [data-testid=recurring-table], ${PANEL} [data-testid=recurring-sync]").length`), 0);
      assert.equal(await evaluate(`document.querySelector("${PANEL} .feature-availability--blocked") !== null`), true, 'execution boundary still shown');
      await shot('ma07-404-unavailable');
    }],

    ['[monitoring-assignment] reflows at 320 CSS px with the table, form and confirmation open', async () => {
      await send('Emulation.setDeviceMetricsOverride', { width: 320, height: 800, deviceScaleFactor: 1, mobile: false });
      try {
        const fits = async (where) => {
          const [scroll, client] = await evaluate('[document.documentElement.scrollWidth, document.documentElement.clientWidth]');
          const wide = scroll > client + 1 ? await evaluate(`JSON.stringify([...document.querySelectorAll('body *')].filter((el) => { if (el.getBoundingClientRect().right <= ${client} + 1) return false; for (let p = el.parentElement; p && p !== document.body; p = p.parentElement) { if (getComputedStyle(p).overflowX !== 'visible') return false; } return true; }).slice(0, 12).map((el) => el.tagName + '.' + el.className + '#' + el.id + ':' + Math.round(el.getBoundingClientRect().right)))`) : '';
          assert.ok(scroll <= client + 1, `${where}: page ${scroll}px wide in a ${client}px viewport ${wide}`);
        };
        await openTab();
        await loadSensor('fixture-sensor-1');
        await waitLoaded('fixture-sensor-1');
        await waitFor('document.querySelector("tr[data-assignment-id=fixture-icmp-1]")?.innerText.includes("edge-sw-1")', 'names');
        await fits('assignment table');
        const region = await evaluate('(() => { const r = document.querySelector("[data-testid=recurring-table]").closest(".provisioning__table-scroll"); return [r.getAttribute("role"), r.getAttribute("aria-label"), r.tabIndex]; })()');
        assert.deepEqual(region, ['region', 'Assignments for Sensor fixture-sensor-1', 0]);
        await clickText(`${PANEL} button`, 'Add SNMP assignment');
        await waitFor('document.getElementById("recurring-field-oids")', 'SNMP form');
        await fits('SNMP form');
        await clickText('[data-testid=recurring-form] button', 'Add to unsaved list');
        await waitFor('document.activeElement?.getAttribute("aria-invalid") === "true"', 'errors shown');
        await fits('SNMP form with errors');
        await pressKey('Escape', 27);
        await rowButton('fixture-icmp-orphan', 'Remove');
        await clickText(`${PANEL} button`, 'Review and save');
        await waitFor('document.querySelector("[data-testid=recurring-confirm]")', 'confirmation');
        await fits('confirmation');
        await shot('ma08-320-confirm');
      } finally {
        await send('Emulation.setDeviceMetricsOverride', { width: 1440, height: 1000, deviceScaleFactor: 1, mobile: false });
      }
    }],

    ['[monitoring-assignment] sync pill, notices, hints and actions meet 4.5:1 text contrast in both themes', async () => {
      for (const theme of ['dark', 'light']) {
        await openTab({ theme });
        await loadSensor('fixture-sensor-1');
        await waitLoaded('fixture-sensor-1');
        await rowButton('fixture-icmp-orphan', 'Remove');
        for (const selector of ['[data-testid=recurring-sync] .status-pill', `${PANEL} .feature-availability--blocked .feature-availability__title`,
          `${PANEL} .feature-availability--blocked .feature-availability__badge`, `${PANEL} .provisioning__hint`, '[data-testid=recurring-changes]',
          `${PANEL} .button--primary`]) {
          const ratio = await contrastOf(selector);
          assert.ok(ratio >= 4.5, `${theme} ${selector} contrast ${ratio.toFixed(2)}:1`);
        }
        await shot(`ma09-contrast-${theme}`);
      }
    }],

    ['[monitoring-endpoint-autofill] selecting a device fills ICMP/SNMP target from primary ACTIVE management endpoint', async () => {
      await openTab();
      await loadSensor('fixture-sensor-1');
      await waitLoaded('fixture-sensor-1');
      await clickText(`${PANEL} button`, 'Add ICMP assignment');
      await waitFor(`document.querySelector('#recurring-field-entity option[value="${E[2]}"]')`, 'device options');
      await fill('#recurring-field-entity', E[2]);
      await waitFor('document.getElementById("recurring-field-target")?.value === "192.0.2.12"', 'ICMP target autofilled');
      assert.equal(await evaluate('document.getElementById("recurring-field-ipVersion").value'), '4');
      assert.match(await evaluate('document.querySelector("[data-testid=recurring-target-hint]").textContent'), /Filled from the device’s primary ACTIVE management address \(192\.0\.2\.12\)/);
      assert.equal(await evaluate('document.querySelector("[data-testid=recurring-target-hint]").dataset.endpointAutofill'), 'filled');
      const gets = await evaluate('globalThis.__fixtureCalls.recurring?.endpointGets ?? []');
      assert.ok(gets.some((g) => g.entityId === E[2] && g.primary === true), 'primary endpoint was read');
      await pressKey('Escape', 27);
      await clickText(`${PANEL} button`, 'Add SNMP assignment');
      await waitFor(`document.querySelector('#recurring-field-entity option[value="${E[1]}"]')`, 'SNMP device options');
      await fill('#recurring-field-entity', E[1]);
      await waitFor('document.getElementById("recurring-field-target")?.value === "192.0.2.11"', 'SNMP target autofilled');
      assert.match(await evaluate('document.querySelector("[data-testid=recurring-target-hint]").textContent'), /192\.0\.2\.11/);
      await shot('ma10-endpoint-autofill');
    }],

    ['[monitoring-endpoint-autofill] missing primary leaves target blank with a truthful notice; manual entry remains', async () => {
      await openTab({ mode: 'ma-endpoint-missing' });
      await loadSensor('fixture-sensor-1');
      await waitLoaded('fixture-sensor-1');
      await clickText(`${PANEL} button`, 'Add ICMP assignment');
      await waitFor(`document.querySelector('#recurring-field-entity option[value="${E[0]}"]')`, 'device options');
      await fill('#recurring-field-entity', E[0]);
      await waitFor('document.querySelector("[data-testid=recurring-target-hint]")?.dataset?.endpointAutofill === "missing"', 'missing notice');
      assert.equal(await evaluate('document.getElementById("recurring-field-target").value'), '');
      assert.match(await evaluate('document.querySelector("[data-testid=recurring-target-hint]").textContent'), /No primary ACTIVE management address is recorded|cannot read it yet/);
      await fill('#recurring-field-target', '192.0.2.10');
      assert.equal(await evaluate('document.getElementById("recurring-field-target").value'), '192.0.2.10', 'manual entry still works');
      await shot('ma11-endpoint-missing');
    }],

    ['[monitoring-endpoint-autofill] concealed 404 leaves target blank; Sensor inventory obligation and known boundaries remain', async () => {
      await openTab({ mode: 'ma-endpoint-404' });
      await loadSensor('fixture-sensor-1');
      await waitLoaded('fixture-sensor-1');
      assert.equal(await evaluate('document.querySelector("[data-testid=recurring-sensor-results]") !== null'), true, 'inventory remains when management endpoints 404');
      assert.equal(await evaluate(`document.querySelector("${PANEL} .feature-availability--blocked") !== null`), true);
      assert.equal(await evaluate(`document.querySelector("${PANEL} .feature-availability--pending") !== null`), true);
      await clickText(`${PANEL} button`, 'Add ICMP assignment');
      await waitFor(`document.querySelector('#recurring-field-entity option[value="${E[2]}"]')`, 'device options');
      await fill('#recurring-field-entity', E[2]);
      await waitFor('document.querySelector("[data-testid=recurring-target-hint]")?.dataset?.endpointAutofill === "missing"', '404 treated as missing/unreadable');
      assert.equal(await evaluate('document.getElementById("recurring-field-target").value'), '', 'never invents an address');
      assert.match(await evaluate('document.querySelector("[data-testid=recurring-target-hint]").textContent'), /cannot read|No primary ACTIVE/);
      await shot('ma12-endpoint-404');
    }],

    ['[monitoring-endpoint-autofill] edit/reopen keeps saved target and does not claim Filled from', async () => {
      await openTab();
      await loadSensor('fixture-sensor-1');
      await waitLoaded('fixture-sensor-1');
      await rowButton('fixture-icmp-1', 'Edit');
      await waitFor('document.querySelector("[data-testid=recurring-target-hint]")?.dataset?.endpointAutofill === "known"', 'edit shows known primary, not filled');
      assert.equal(await evaluate('document.getElementById("recurring-field-target").value'), '192.0.2.10', 'saved target kept');
      const hint = await evaluate('document.querySelector("[data-testid=recurring-target-hint]").textContent');
      assert.match(hint, /Primary ACTIVE management address is 192\.0\.2\.10/);
      assert.match(hint, /Saved target was kept/);
      assert.doesNotMatch(hint, /Filled from/);
      await shot('ma13-endpoint-edit-known');
    }],
  ];
};
