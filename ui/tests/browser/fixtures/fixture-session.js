// CONTROLLED FIXTURE session: injects the fixture transport, always labelled CONTROLLED_FIXTURE.
(function () {
  globalThis.__platformMonitoringSession = {
    evidenceClass: 'CONTROLLED_FIXTURE',
    transport: (path, init) => {
      // Honour AbortSignal so superseded entity-name lookups do not resolve after cancel.
      if (init && init.signal && init.signal.aborted) {
        return Promise.reject(Object.assign(new Error('The operation was aborted'), { name: 'AbortError' }));
      }
      return globalThis.__fixtureHandler(path, init);
    },
  };
})();
