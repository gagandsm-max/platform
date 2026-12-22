// [home-cx] Operational Home journeys: estate composition, next-step CTAs, fixture labelling, 320px reflow.
export default (h) => {
  const { assert, open, waitFor, evaluate, clickText, shot, send, sleep, FIXTURE } = h;

  const overflowAt320 = async (route) => {
    await send('Emulation.setDeviceMetricsOverride', { width: 320, height: 900, deviceScaleFactor: 1, mobile: false });
    try {
      await open({ ...FIXTURE, route });
      await waitFor('document.querySelector("[data-testid=home-journeys]")', 'journeys');
      await sleep(300);
      return await evaluate(`(() => {
        const limit = document.documentElement.clientWidth;
        const scroll = document.documentElement.scrollWidth;
        const offenders = [];
        for (const el of document.querySelectorAll('body *')) {
          const r = el.getBoundingClientRect();
          if (r.width === 0 || r.right <= limit + 1) continue;
          let clipped = false;
          for (let p = el.parentElement; p && p !== document.body; p = p.parentElement) {
            const ox = getComputedStyle(p).overflowX;
            if ((ox === 'auto' || ox === 'scroll' || ox === 'hidden' || ox === 'clip') && p.getBoundingClientRect().right <= limit + 1) {
              clipped = true;
              break;
            }
          }
          if (!clipped) {
            offenders.push((el.className && typeof el.className === 'string' ? '.' + el.className.split(' ')[0] : el.tagName.toLowerCase()) + '@' + Math.round(r.right));
          }
        }
        return { scroll, limit, offenders: [...new Set(offenders)].slice(0, 8) };
      })()`);
    } finally {
      await send('Emulation.setDeviceMetricsOverride', { width: 1440, height: 1000, deviceScaleFactor: 1, mobile: false });
    }
  };

  return [
    ['[home-cx] Home shows estate status plus journey CTAs without fabricating counts', async () => {
      await open({ ...FIXTURE, route: '/' });
      await waitFor('document.querySelector(".home-overview__cards")', 'estate cards');
      await waitFor('document.querySelector("[data-testid=home-journeys]")', 'journeys nav');
      const body = await evaluate('document.querySelector(".home-overview").innerText');
      assert.match(body, /Estate status/);
      assert.match(body, /Continue into/);
      assert.match(body, /Controlled fixture|not live/i);
      assert.match(body, /Discover and onboard/);
      assert.match(body, /Configure recurring monitoring/);
      assert.match(body, /Credential profiles/);
      assert.match(body, /Device inventory/);
      assert.match(body, /Alert console/);
      assert.match(body, /Incident console/);
      assert.match(body, /Business service health/);
      assert.match(body, /False-alert policies/);
      assert.match(body, /Maintenance and suppression/);
      assert.match(body, /Network health/);
      assert.match(body, /Infrastructure health/);
      assert.match(body, /Reports/);
      assert.match(body, /Operational intelligence pipeline/);
      assert.match(body, /Network configuration \(NCM\)/);
      assert.match(body, /Usage and licensing/);
      // Catalogue must match resolveHomeJourneys() — includes OI, NCM shell and Usage & Licensing.
      const ids = await evaluate('[...document.querySelectorAll("[data-journey-id]")].map((el) => el.dataset.journeyId)');
      assert.deepEqual(ids, [
        'discovery-onboarding',
        'monitoring-configuration',
        'credential-profiles',
        'device-inventory',
        'alert-console',
        'incident-console',
        'business-service-health',
        'false-alert-policies',
        'maintenance-suppression',
        'network-health',
        'infrastructure-health',
        'reports',
        'operational-intelligence',
        'ncm-overview',
        'usage-licensing',
      ]);
      assert.equal(await evaluate('document.querySelectorAll("[data-evidence-label=true]").length'), 1);
      const readyStates = await evaluate('[...document.querySelectorAll(".home-overview__cards [data-source-state]")].map((el) => el.dataset.sourceState)');
      assert.deepEqual(readyStates, ['ready', 'ready', 'ready'], 'estate cards keep independent source states');
      assert.equal(await evaluate('document.querySelectorAll(".home-card__unavailable").length'), 0);

      // Failed source must stay unavailable — never a fabricated ready zero.
      await open({ ...FIXTURE, route: '/', mode: 'flaky' });
      const alertCard = 'document.querySelector("section[aria-labelledby=home-alerts-title]")';
      await waitFor(`${alertCard}?.dataset.sourceState === "unavailable"`, 'alerts card unavailable after failed read');
      assert.match(await evaluate(`${alertCard}.innerText`), /Unavailable/);
      assert.doesNotMatch(await evaluate(`${alertCard}.innerText`), /\b0\b|No open alerts/);
      const states = await evaluate('[...document.querySelectorAll(".home-overview__cards [data-source-state]")].map((el) => ({ id: el.getAttribute("aria-labelledby"), state: el.dataset.sourceState }))');
      assert.ok(states.every((row) => row.state === 'ready' || row.state === 'unavailable'), JSON.stringify(states));
      assert.ok(states.some((row) => row.state === 'unavailable'), JSON.stringify(states));
      assert.equal(await evaluate('document.querySelector("section[aria-labelledby=home-alerts-title] .home-card__unavailable") !== null'), true);
      await shot('home-cx-01-estate-journeys');
    }],

    ['[home-cx] Journey CTA navigates into provisioning Discovery tab without inventing a workspace', async () => {
      await open({ ...FIXTURE, route: '/' });
      await waitFor('document.querySelector("[data-testid=home-journey-discovery-onboarding]")', 'discovery CTA');
      await clickText('[data-testid=home-journey-discovery-onboarding]', 'Open provisioning');
      await waitFor('location.pathname === "/provisioning" && location.search.includes("tab=discovery")', 'discovery deep link');
      await waitFor('document.getElementById("provisioning-tab-discovery")?.getAttribute("aria-selected") === "true"', 'discovery tab selected');
      await waitFor('document.querySelector("[data-primary-nav-id=provisioning]")', 'provisioning landing');
    }],

    ['[home-cx] Monitoring and credentials journeys open the matching provisioning tabs', async () => {
      await open({ ...FIXTURE, route: '/' });
      await waitFor('document.querySelector("[data-testid=home-journey-monitoring-configuration]")', 'monitoring CTA');
      await clickText('[data-testid=home-journey-monitoring-configuration]', 'Open monitoring configuration');
      await waitFor('location.pathname === "/provisioning" && location.search.includes("tab=recurring")', 'recurring deep link');
      await waitFor('document.getElementById("provisioning-tab-recurring")?.getAttribute("aria-selected") === "true"', 'recurring tab selected');

      await open({ ...FIXTURE, route: '/' });
      await waitFor('document.querySelector("[data-testid=home-journey-credential-profiles]")', 'credentials CTA');
      await clickText('[data-testid=home-journey-credential-profiles]', 'Open credential profiles');
      await waitFor('location.pathname === "/provisioning" && location.search.includes("tab=credentials")', 'credentials deep link');
      await waitFor('document.getElementById("provisioning-tab-credentials")?.getAttribute("aria-selected") === "true"', 'credentials tab selected');
    }],

    ['[home-cx] Same-pathname App navigateTo clear re-syncs provisioning tab to review', async () => {
      // SF1: App.navigateTo changes search without popstate while ProvisioningWorkflow stays mounted
      // (provisioning is sidebar:false). Must go through window.__platformNavigateTo, not synthetic popstate.
      await open({ ...FIXTURE, route: '/' });
      await waitFor('document.querySelector("[data-testid=home-journey-monitoring-configuration]")', 'monitoring CTA');
      await clickText('[data-testid=home-journey-monitoring-configuration]', 'Open monitoring configuration');
      await waitFor('document.getElementById("provisioning-tab-recurring")?.getAttribute("aria-selected") === "true"', 'recurring selected');
      await waitFor('typeof window.__platformNavigateTo === "function"', 'App navigateTo harness');
      await evaluate('window.__platformNavigateTo("/provisioning")');
      await waitFor('location.pathname === "/provisioning" && location.search === ""', 'tab query cleared via navigateTo');
      await waitFor('document.getElementById("provisioning-tab-review")?.getAttribute("aria-selected") === "true"', 'review selected after App navigateTo');
      assert.equal(await evaluate('document.getElementById("provisioning-tab-recurring")?.getAttribute("aria-selected")'), 'false');
    }],

    ['[home-cx] Alert, incident, service-health, false-alert and maintenance journey CTAs reach existing workspace paths', async () => {
      await open({ ...FIXTURE, route: '/' });
      await waitFor('document.querySelector("[data-testid=home-journey-alert-console]")', 'alert CTA');
      await clickText('[data-testid=home-journey-alert-console]', 'Open alert console');
      await waitFor('location.pathname === "/alert-console"', 'alert console path');

      await open({ ...FIXTURE, route: '/' });
      await waitFor('document.querySelector("[data-testid=home-journey-incident-console]")', 'incident CTA');
      await clickText('[data-testid=home-journey-incident-console]', 'Open incidents');
      await waitFor('location.pathname === "/incident-console"', 'incident console path');

      await open({ ...FIXTURE, route: '/' });
      await waitFor('document.querySelector("[data-testid=home-journey-business-service-health]")', 'service health CTA');
      await clickText('[data-testid=home-journey-business-service-health]', 'Open service health');
      await waitFor('location.pathname === "/business-service-health"', 'service health path');

      await open({ ...FIXTURE, route: '/' });
      await waitFor('document.querySelector("[data-testid=home-journey-false-alert-policies]")', 'policy CTA');
      await clickText('[data-testid=home-journey-false-alert-policies]', 'Open false-alert policies');
      await waitFor('location.pathname === "/false-alert-qualification"', 'false-alert path');

      await open({ ...FIXTURE, route: '/' });
      await waitFor('document.querySelector("[data-testid=home-journey-maintenance-suppression]")', 'maintenance CTA');
      await clickText('[data-testid=home-journey-maintenance-suppression]', 'Open maintenance');
      await waitFor('location.pathname === "/maintenance-suppression"', 'maintenance path');
    }],

    ['[home-cx] Reports journey opens the primary /reports category landing', async () => {
      await open({ ...FIXTURE, route: '/' });
      await waitFor('document.querySelector("[data-testid=home-journey-reports]")', 'reports CTA');
      await clickText('[data-testid=home-journey-reports]', 'Open reports');
      await waitFor('location.pathname === "/reports"', 'reports path');
      await waitFor('document.querySelector("[data-primary-nav-id=reports]")', 'reports category');
      // Tip has reporting wired: fixture session must land on the reporting surface, labelled
      // non-live — never an empty fabricated estate or a live "Available" claim.
      await waitFor('document.querySelector("[data-testid=reporting-workflow], [data-testid=reporting-unavailable]")', 'reporting surface');
      const badge = await evaluate('document.querySelector(".workspace-header__badges .status-pill")?.textContent?.trim()');
      assert.match(badge, /Fixture — not live|Not available in this release|Sign-in required/);
      assert.doesNotMatch(badge, /^Available$/);
      assert.equal(await evaluate('document.querySelector(".workspace-header__badges [data-capability]")?.dataset?.capability'), 'PENDING_BACKEND');
      assert.equal(await evaluate('document.querySelector(".page-state--empty") !== null'), false);
      await shot('home-cx-03-reports-landing');
    }],

    ['[home-cx] Operational intelligence journey deep-links /reports?tab=pipeline', async () => {
      // Reporting + OI fixtures required so the workflow tabs mount (bare FIXTURE conceals report-definitions).
      await open({
        shims: 'fixture-data,fixture-reporting,fixture-oi-status,fixture-session',
        route: '/',
      });
      await waitFor('document.querySelector("[data-testid=home-journey-operational-intelligence]")', 'OI CTA');
      await clickText('[data-testid=home-journey-operational-intelligence]', 'Open pipeline status');
      await waitFor('location.pathname === "/reports"', 'reports path');
      await waitFor('location.search.includes("tab=pipeline")', 'pipeline query');
      await waitFor('document.querySelector("[data-testid=reporting-workflow]")', 'reporting workflow');
      await waitFor('document.querySelector("#reporting-tab-pipeline[aria-selected=\\"true\\"]")', 'pipeline tab selected');
      await waitFor('document.querySelector("[data-testid=oi-status-panel], [data-testid=oi-status-unavailable]")', 'OI surface');
      await shot('home-cx-03b-oi-pipeline');
    }],

    ['[home-cx] Device inventory journey reaches ICMP typed-evidence NO_DATA without device-down', async () => {
      await open({ ...FIXTURE, route: '/' });
      await waitFor('document.querySelector("[data-testid=home-journey-device-inventory]")', 'inventory CTA');
      await clickText('[data-testid=home-journey-device-inventory]', 'Open inventory');
      await waitFor('location.pathname === "/inventory"', 'inventory route');
      await waitFor('document.body.innerText.includes("Fixture tenant")', 'tenant list');
      await clickText('button', 'Fixture tenant');
      await waitFor('document.body.innerText.includes("edge-sw-1 (fixture)")', 'entity list');
      await waitFor('document.querySelector("[data-testid=entity-site-filter] option[value=\\"018f0e0a-0000-7000-8000-0000000000c8\\"]")', 'site filter options');
      await evaluate('(() => { const s = document.querySelector("[data-testid=entity-site-filter]"); s.value = "018f0e0a-0000-7000-8000-0000000000c8"; s.dispatchEvent(new Event("change", { bubbles: true })); return s.value; })()');
      await clickText('button', 'Apply filters');
      await waitFor('document.body.innerText.includes("edge-sw-1 (fixture)") && !document.body.innerText.includes("core-rtr-1 (fixture)")', 'site-filtered entity list');
      await clickText('button', 'edge-sw-1 (fixture)');
      await waitFor('document.querySelector("[data-testid=icmp-typed-evidence-state]")', 'typed evidence');
      const copy = await evaluate('document.querySelector("[data-testid=icmp-typed-evidence-state]").innerText');
      assert.match(copy, /not device down/i);
      assert.doesNotMatch(copy, /DEVICE_DOWN/);
      assert.equal(await evaluate('document.querySelector("[data-testid=icmp-typed-evidence]").getAttribute("data-state")'), 'ok');
      assert.equal(await evaluate('document.querySelector("[data-testid=icmp-typed-evidence-state]").getAttribute("data-evidence-state")'), 'NO_DATA');
      await shot('home-cx-04-inventory-icmp-typed-evidence');
    }],

    ['[home-cx] Journey CTAs are keyboard-focusable and Home reflows at 320 CSS px', async () => {
      await open({ ...FIXTURE, route: '/' });
      await waitFor('document.querySelector("[data-testid=home-journey-device-inventory]")', 'inventory CTA');
      const focusable = await evaluate(`(() => {
        const button = document.querySelector('[data-testid=home-journey-device-inventory]');
        button.focus();
        return {
          active: document.activeElement === button,
          tag: document.activeElement?.tagName,
          type: document.activeElement?.getAttribute('type'),
        };
      })()`);
      assert.deepEqual(focusable, { active: true, tag: 'BUTTON', type: 'button' });

      const r = await overflowAt320('/');
      assert.ok(r.scroll <= r.limit + 1, `home: page ${r.scroll}px in ${r.limit}px; overflowing: ${r.offenders.join(', ')}`);
      await shot('home-cx-02-320-reflow');
    }],
  ];
};
