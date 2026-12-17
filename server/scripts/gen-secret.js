// Prints a 32-byte random hex string. Used by start-win.cmd and deploy scripts.
console.log(require('crypto').randomBytes(32).toString('hex'));
