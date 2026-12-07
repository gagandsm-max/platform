// CONTROLLED FIXTURE session: injects the fixture transport, always labelled CONTROLLED_FIXTURE.
(function () {
  globalThis.__platformMonitoringSession = {
    evidenceClass: 'CONTROLLED_FIXTURE',
    transport: (path, init) => globalThis.__fixtureHandler(path, init),
  };
})();
