// Shell-level accessibility regressions: reflow, contrast and focus outside feature lanes.
export default (h) => {
  const overflowAt320 = async (route) => {
    await h.send('Emulation.setDeviceMetricsOverride', { width: 320, height: 800, deviceScaleFactor: 1, mobile: false });
    try {
      await h.open({ ...h.FIXTURE, route });
      await h.sleep(400);
      return await h.evaluate(`(() => {
        const limit = document.documentElement.clientWidth;
        const scroll = document.documentElement.scrollWidth;
        const offenders = [];
        for (const el of document.querySelectorAll('body *')) {
          const r = el.getBoundingClientRect();
          if (r.width === 0 || r.right <= limit + 1) continue;
          let clipped = false;
          for (let p = el.parentElement; p && p !== document.body; p = p.parentElement) {
            const ox = getComputedStyle(p).overflowX;
            if ((ox === 'auto' || ox === 'scroll' || ox === 'hidden' || ox === 'clip') && p.getBoundingClientRect().right <= limit + 1) { clipped = true; break; }
          }
          if (!clipped) offenders.push((el.className && typeof el.className === 'string' ? '.' + el.className.split(' ')[0] : el.tagName.toLowerCase()) + '@' + Math.round(r.right));
        }
        return { scroll, limit, offenders: [...new Set(offenders)].slice(0, 8) };
      })()`);
    } finally {
      await h.send('Emulation.setDeviceMetricsOverride', { width: 1440, height: 1000, deviceScaleFactor: 1, mobile: false });
    }
  };
  return [
    ['[main-a11y] home and alerts category reflow at 320 CSS px', async () => {
      for (const route of ['/', '/alerts']) {
        const r = await overflowAt320(route);
        h.assert.ok(r.scroll <= r.limit + 1, `${route}: page ${r.scroll}px in ${r.limit}px; overflowing: ${r.offenders.join(', ')}`);
      }
    }],
    ['[main-a11y] secondary text and focus rings meet contrast and 3px width in both themes', async () => {
      for (const theme of ['light', 'dark']) {
        await h.open({ ...h.FIXTURE, route: '/', theme });
        await h.waitFor('document.querySelector(".nav-group__title, .sidebar__group-title, [class*=group-title]")', 'nav group title');
        const ratio = await h.contrastOf('.nav-group__title, .sidebar__group-title, [class*=group-title]');
        h.assert.ok(ratio >= 4.5, `${theme} nav group title contrast ${ratio.toFixed(2)}:1`);
      }
      const widths = await h.evaluate(`(() => {
        const out = {};
        for (const sheet of document.styleSheets) {
          let rules; try { rules = sheet.cssRules; } catch { continue; }
          for (const rule of rules) {
            if (rule.selectorText && rule.selectorText.includes(':focus-visible') && rule.style.outlineWidth) out[rule.selectorText] = rule.style.outlineWidth;
          }
        }
        return out;
      })()`);
      const thin = Object.entries(widths).filter(([, w]) => w !== '3px');
      h.assert.deepEqual(thin, [], 'every focus-visible outline is 3px');
    }],
    ['[main-a11y] Escape closes the discovery form and returns focus, except inside a select', async () => {
      await h.open({ ...h.FIXTURE, route: '/provisioning' });
      await h.waitFor('document.querySelector(".provisioning__row-link")', 'review rows');
      await h.clickText('[role=tab]', 'Discovery');
      await h.clickText('button', 'New discovery');
      await h.waitFor('document.getElementById("provisioning-discovery-name")', 'discovery form');
      const select = await h.evaluate('Boolean(document.querySelector("#provisioning-discovery-form select"))');
      if (select) {
        await h.evaluate('document.querySelector("#provisioning-discovery-form select").focus()');
        await h.pressKey('Escape', 27);
        h.assert.ok(await h.evaluate('Boolean(document.getElementById("provisioning-discovery-form"))'), 'Escape in a select keeps the form open');
      }
      await h.evaluate('document.getElementById("provisioning-discovery-name").focus()');
      await h.pressKey('Escape', 27);
      await h.waitFor('!document.getElementById("provisioning-discovery-form")', 'form closed');
      h.assert.equal(await h.evaluate('document.activeElement?.textContent?.trim()'), 'New discovery');
      h.assert.equal(await h.evaluate('[...document.querySelectorAll("button")].find((b) => b.textContent.trim() === "New discovery").getAttribute("aria-expanded")'), 'false');
    }],
  ];
};
