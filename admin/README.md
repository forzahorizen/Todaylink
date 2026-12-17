# FinalTask admin console

Static HTML/CSS/JavaScript admin UI.  It calls the same-origin `/api/admin`
endpoints supplied by the server.  `data.js` contains fictional, sanitized demo
records only; production data is never stored in this directory.

Serve these files from the backend or a reverse proxy over HTTPS.  Configure
strong admin authentication/TOTP on the server before exposing the console.
