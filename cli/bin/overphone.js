#!/usr/bin/env node
'use strict';

const { main } = require('../dist/src/cli.js');

main(process.argv.slice(2)).then((code) => {
  process.exitCode = code;
}).catch((error) => {
  const message = error instanceof Error ? error.message : String(error);
  console.error(`Error: ${message}`);
  process.exitCode = 1;
});
