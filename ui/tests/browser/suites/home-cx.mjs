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
      assert.match(body, /Device inventory/);
      assert.match(body, /Alert console/);
      assert.match(body, /False-alert policies/);
      assert.match(body, /Network health/);
      assert.match(body, /Infrastructure health/);
      assert.match(body, /Reports/);
      const ids = await evaluate('[...document.querySelectorAll("[data-journey-id]")].map((el) => el.dataset.journeyId)');
      assert.deepEqual(ids, [
        'discovery-onboarding',
        'monitoring-configuration',
        'device-inventory',
        'alert-console',
        'false-alert-policies',
        'network-health',
        'infrastructure-health',
        'reports',
      ]);
      assert.equal(await evaluate('document.querySelectorAll("[data-evidence-label=true]").length'), 1);
      await shot('home-cx-01-estate-journeys');
    }],

    ['[home-cx] Journey CTA navigates into provisioning without inventing a workspace', async () => {
      await open({ ...FIXTURE, route: '/' });
      await waitFor('document.querySelector("[data-testid=home-journey-discovery-onboarding]")', 'discovery CTA');
      await clickText('[data-testid=home-journey-discovery-onboarding]', 'Open provisioning');
      await waitFor('location.pathname === "/provisioning"', 'provisioning route');
      await waitFor('document.querySelector("[data-primary-nav-id=provisioning]")', 'provisioning landing');
    }],

    ['[home-cx] Alert console and false-alert journey CTAs reach existing workspace paths', async () => {
      await open({ ...FIXTURE, route: '/' });
      await waitFor('document.querySelector("[data-testid=home-journey-alert-console]")', 'alert CTA');
      await clickText('[data-testid=home-journey-alert-console]', 'Open alert console');
      await waitFor('location.pathname === "/alert-console"', 'alert console path');

      await open({ ...FIXTURE, route: '/' });
      await waitFor('document.querySelector("[data-testid=home-journey-false-alert-policies]")', 'policy CTA');
      await clickText('[data-testid=home-journey-false-alert-policies]', 'Open false-alert policies');
      await waitFor('location.pathname === "/false-alert-qualification"', 'false-alert path');
    }],

    ['[home-cx] Reports journey opens the primary /reports category landing', async () => {
      await open({ ...FIXTURE, route: '/' });
      await waitFor('document.querySelector("[data-testid=home-journey-reports]")', 'reports CTA');
      await clickText('[data-testid=home-journey-reports]', 'Open reports');
      await waitFor('location.pathname === "/reports"', 'reports path');
      await waitFor('document.querySelector("[data-primary-nav-id=reports]")', 'reports category');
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
