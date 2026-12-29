import { defineComponent, h } from "vue";

// Lucide-style outline icons. 24-unit viewBox, currentColor stroke, 1.6px stroke
// width, round caps and joins. Sized via the `size` prop (default 18px) and
// re-coloured via currentColor on .nav-item .icon — never hard-code stroke
// colours here.
//
// Pfade sind direkt aus den Lucide-Quellen ueberommen, gleiches Set wie im
// Bastion-Design-Handoff. Wenn ein Icon fehlt: lucide.dev nachschlagen,
// 24-unit viewBox, paths kopieren.

export const PATHS = {
  // Layout-grid: 4 Quadrate
  dashboard: [
    '<rect width="7" height="7" x="3" y="3" rx="1"/>',
    '<rect width="7" height="7" x="14" y="3" rx="1"/>',
    '<rect width="7" height="7" x="14" y="14" rx="1"/>',
    '<rect width="7" height="7" x="3" y="14" rx="1"/>',
  ],

  // monitor-smartphone — der Peer-Begriff bei uns sind Endgeraete.
  peers: [
    '<path d="M18 8V6a2 2 0 0 0-2-2H4a2 2 0 0 0-2 2v7a2 2 0 0 0 2 2h2"/>',
    '<path d="M10 19v-3.96 3.36"/>',
    '<path d="M7 19h5"/>',
    '<rect width="6" height="10" x="16" y="12" rx="2"/>',
  ],

  // network — Hub mit Kindern (Hierarchie)
  networks: [
    '<rect x="16" y="16" width="6" height="6" rx="1"/>',
    '<rect x="2" y="16" width="6" height="6" rx="1"/>',
    '<rect x="9" y="2" width="6" height="6" rx="1"/>',
    '<path d="M5 16v-3a1 1 0 0 1 1-1h12a1 1 0 0 1 1 1v3"/>',
    '<path d="M12 12V8"/>',
  ],

  // radio-tower — ein zweiter, entfernter Hub (edge-hub-entity, 1.2.0)
  edgeHub: [
    '<path d="M4.9 16.1C1 12.2 1 5.8 4.9 1.9"/>',
    '<path d="M7.8 4.7a6.14 6.14 0 0 0-.8 7.5"/>',
    '<circle cx="12" cy="9" r="2"/>',
    '<path d="M16.2 4.8c2 2 2.26 5.11.8 7.47"/>',
    '<path d="M19.1 1.9a9.96 9.96 0 0 1 0 14.2"/>',
    '<path d="M9.5 18h5"/>',
    '<path d="m8 22 4-11 4 11"/>',
  ],

  // server-cog — generischer Resourcen-Sammelpunkt (Liste aller Hosts)
  resources: [
    '<path d="M5 10H4a2 2 0 0 1-2-2V4a2 2 0 0 1 2-2h16a2 2 0 0 1 2 2v4a2 2 0 0 1-2 2h-1"/>',
    '<path d="M5 14H4a2 2 0 0 0-2 2v4a2 2 0 0 0 2 2h16a2 2 0 0 0 2-2v-4a2 2 0 0 0-2-2h-1"/>',
    '<path d="M6 6h.01"/>',
    '<path d="M6 18h.01"/>',
    '<circle cx="12" cy="12" r="3"/>',
    '<path d="M12 8.5V10"/>',
    '<path d="M12 14v1.5"/>',
    '<path d="M16.5 10.5 15 11.5"/>',
    '<path d="M9 12.5 7.5 13.5"/>',
    '<path d="m7.5 10.5 1.5 1"/>',
    '<path d="m15 12.5 1.5 1"/>',
  ],

  // ---- Peer-Gerätetypen ----

  // laptop
  laptop: [
    '<path d="M20 16V7a2 2 0 0 0-2-2H6a2 2 0 0 0-2 2v9m16 0H4m16 0 1.28 2.55a1 1 0 0 1-.9 1.45H3.62a1 1 0 0 1-.9-1.45L4 16"/>',
  ],

  // desktop — Monitor mit Standfuss
  desktop: [
    '<rect width="20" height="14" x="2" y="3" rx="2"/>',
    '<line x1="8" x2="16" y1="21" y2="21"/>',
    '<line x1="12" x2="12" y1="17" y2="21"/>',
  ],

  // mobile — Smartphone
  mobile: [
    '<rect width="14" height="20" x="5" y="2" rx="2"/>',
    '<path d="M12 18h.01"/>',
  ],

  // tablet
  tablet: [
    '<rect width="16" height="20" x="4" y="2" rx="2"/>',
    '<path d="M12 18h.01"/>',
  ],

  // server — Rack-Server
  server: [
    '<rect width="20" height="8" x="2" y="2" rx="2"/>',
    '<rect width="20" height="8" x="2" y="14" rx="2"/>',
    '<line x1="6" x2="6.01" y1="6" y2="6"/>',
    '<line x1="6" x2="6.01" y1="18" y2="18"/>',
  ],

  // rotate-ccw — Lucide MIT (key rotation)
  rotate: [
    '<polyline points="1 4 1 10 7 10"/>',
    '<path d="M3.51 15a9 9 0 1 0 .49-3.27"/>',
  ],

  // trash — Lucide MIT
  trash: [
    '<polyline points="3 6 5 6 21 6"/>',
    '<path d="M19 6l-1 14a2 2 0 0 1-2 2H8a2 2 0 0 1-2-2L5 6"/>',
    '<path d="M10 11v6"/>',
    '<path d="M14 11v6"/>',
    '<path d="M9 6V4h6v2"/>',
  ],

  // shield — Lucide MIT (admin/privilege actions)
  shield: [
    '<path d="M12 22s8-4 8-10V5l-8-3-8 3v7c0 6 8 10 8 10z"/>',
  ],

  // key-round — Lucide MIT (WebAuthn security key, ADR-0028)
  key: [
    '<path d="M2.586 17.414A2 2 0 0 0 2 18.828V21a1 1 0 0 0 1 1h3a1 1 0 0 0 1-1v-1a1 1 0 0 1 1-1h1a1 1 0 0 0 1-1v-1a1 1 0 0 1 1-1h.172a2 2 0 0 0 1.414-.586l.814-.814a6.5 6.5 0 1 0-4-4z"/>',
    '<circle cx="16.5" cy="7.5" r=".5" fill="currentColor"/>',
  ],

  // shield-off — Lucide MIT (revoke admin)
  'shield-off': [
    '<path d="M19.69 14a6.9 6.9 0 0 0 .31-2V5l-8-3-3.16 1.18"/>',
    '<path d="M4.73 4.73L4 5v7c0 6 8 10 8 10a20.3 20.3 0 0 0 5.62-4.38"/>',
    '<line x1="1" x2="23" y1="1" y2="23"/>',
  ],

  // qr-code — Lucide MIT
  'qr-code': [
    '<rect width="5" height="5" x="3" y="3" rx="1"/>',
    '<rect width="5" height="5" x="16" y="3" rx="1"/>',
    '<rect width="5" height="5" x="3" y="16" rx="1"/>',
    '<path d="M21 16h-3a2 2 0 0 0-2 2v3"/>',
    '<line x1="21" x2="21" y1="21" y2="21"/>',
    '<path d="M12 7v3a2 2 0 0 1-2 2H7"/>',
    '<line x1="3" x2="3" y1="12" y2="12"/>',
    '<line x1="12" x2="12" y1="3" y2="3"/>',
  ],

  // pause-circle — Lucide MIT (disable)
  'pause-circle': [
    '<circle cx="12" cy="12" r="10"/>',
    '<line x1="10" x2="10" y1="15" y2="9"/>',
    '<line x1="14" x2="14" y1="15" y2="9"/>',
  ],

  // play-circle — Lucide MIT (enable)
  'play-circle': [
    '<circle cx="12" cy="12" r="10"/>',
    '<polygon points="10 8 16 12 10 16 10 8"/>',
  ],

  // external-link — Lucide MIT (view as user)
  'external-link': [
    '<path d="M18 13v6a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V8a2 2 0 0 1 2-2h6"/>',
    '<polyline points="15 3 21 3 21 9"/>',
    '<line x1="10" x2="21" y1="14" y2="3"/>',
  ],

  // edit (pencil) — Lucide MIT
  edit: [
    '<path d="M11 4H4a2 2 0 0 0-2 2v14a2 2 0 0 0 2 2h14a2 2 0 0 0 2-2v-7"/>',
    '<path d="M18.5 2.5a2.121 2.121 0 0 1 3 3L12 15l-4 1 1-4 9.5-9.5z"/>',
  ],

  // monitor — Lucide MIT
  monitor: [
    '<rect width="20" height="14" x="2" y="3" rx="2"/>',
    '<line x1="8" x2="16" y1="21" y2="21"/>',
    '<line x1="12" x2="12" y1="17" y2="21"/>',
  ],

  // download — Lucide MIT
  download: [
    '<path d="M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4"/>',
    '<polyline points="7 10 12 15 17 10"/>',
    '<line x1="12" x2="12" y1="15" y2="3"/>',
  ],

  // ---- Resource-Typen fuer Topology + Resourcen-Liste ----

  // monitor — Workstation/Server
  computer: [
    '<rect width="20" height="14" x="2" y="3" rx="2"/>',
    '<line x1="8" x2="16" y1="21" y2="21"/>',
    '<line x1="12" x2="12" y1="17" y2="21"/>',
  ],

  // printer — Netzwerk-Drucker
  printer: [
    '<path d="M6 9V2h12v7"/>',
    '<path d="M6 18H4a2 2 0 0 1-2-2v-5a2 2 0 0 1 2-2h16a2 2 0 0 1 2 2v5a2 2 0 0 1-2 2h-2"/>',
    '<rect width="12" height="8" x="6" y="14"/>',
  ],

  // hard-drive — NAS / Storage
  nas: [
    '<line x1="22" x2="2" y1="12" y2="12"/>',
    '<path d="M5.45 5.11 2 12v6a2 2 0 0 0 2 2h16a2 2 0 0 0 2-2v-6l-3.45-6.89A2 2 0 0 0 16.76 4H7.24a2 2 0 0 0-1.79 1.11z"/>',
    '<line x1="6" x2="6.01" y1="16" y2="16"/>',
    '<line x1="10" x2="10.01" y1="16" y2="16"/>',
  ],

  // Router/Layer-3-Switch (FRITZ!Box, UCG, OPNsense, Mikrotik …). Bewusst OHNE
  // Funkwellen: die lesen sich als Access Point, und genau der bekommt jetzt
  // sein eigenes Icon (unten) statt sich das des Routers zu leihen. Das
  // Gehäuse trägt stattdessen zwei gegenläufige Pfeile: weiterleiten zwischen
  // zwei Netzen. Ein Extender bleibt weiterhin ohne eigenen Typ — er reicht
  // ein Netz nur weiter, er trennt keines.
  router: [
    '<rect width="20" height="8" x="2" y="14" rx="2"/>',
    '<path d="M6.01 18H6"/>',
    '<path d="M10.01 18H10"/>',
    '<path d="M8 12V5"/>',
    '<path d="m5 8 3-3 3 3"/>',
    '<path d="M16 5v7"/>',
    '<path d="m13 9 3 3 3-3"/>',
  ],

  // wifi — Access Point (reines Funknetz, kein Layer-3-Routing). Genau die
  // Funkbögen, die aus dem Router-Icon oben deshalb entfernt wurden.
  accesspoint: [
    '<path d="M12 20h.01"/>',
    '<path d="M2 8.82a15 15 0 0 1 20 0"/>',
    '<path d="M5 12.859a10 10 0 0 1 14 0"/>',
    '<path d="M8.5 16.429a5 5 0 0 1 7 0"/>',
  ],

  // video — Kamera (RTSP/ONVIF/Web-UI)
  camera: [
    '<path d="m22 8-6 4 6 4V8Z"/>',
    '<rect width="14" height="12" x="2" y="6" rx="2" ry="2"/>',
  ],

  // home — Smarthome / IoT-Bridges (Hue, HomeAssistant, Smart-Plugs)
  iot: [
    '<path d="m3 9 9-7 9 7v11a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2z"/>',
    '<polyline points="9 22 9 12 15 12 15 22"/>',
  ],

  // server — Virtualisierungs-Host (Proxmox, ESXi, TrueNAS-Scale)
  "virt-host": [
    '<rect width="20" height="8" x="2" y="2" rx="2" ry="2"/>',
    '<rect width="20" height="8" x="2" y="14" rx="2" ry="2"/>',
    '<line x1="6" x2="6.01" y1="6" y2="6"/>',
    '<line x1="6" x2="6.01" y1="18" y2="18"/>',
  ],

  // rack cabinet — dedizierter Rackserver (z.B. Dell PowerEdge), abgesetzt vom
  // virt-host-Look. Vier Höheneinheiten mit Status-LED + Slot-Linie.
  rackserver: [
    '<rect width="16" height="20" x="4" y="2" rx="2"/>',
    '<path d="M8 6h.01"/>',
    '<path d="M8 10h.01"/>',
    '<path d="M8 14h.01"/>',
    '<path d="M8 18h.01"/>',
    '<path d="M12 6h4"/>',
    '<path d="M12 10h4"/>',
    '<path d="M12 14h4"/>',
    '<path d="M12 18h4"/>',
  ],

  // monitor-smartphone — NanoKVM / KVM-over-IP (Remote-Konsole): Konsole am
  // Gerät, wie ein Endgerät erreichbar. Out-of-Band, sicherheitskritisch.
  kvm: [
    '<path d="M18 8V6a2 2 0 0 0-2-2H4a2 2 0 0 0-2 2v7a2 2 0 0 0 2 2h2"/>',
    '<path d="M10 19v-3.96 3.36"/>',
    '<path d="M7 19h5"/>',
    '<rect width="6" height="10" x="16" y="12" rx="2"/>',
  ],

  // cpu — Out-of-Band-Management (IPMI, iDRAC, iLO). Sicherheitskritisch.
  management: [
    '<rect x="4" y="4" width="16" height="16" rx="2"/>',
    '<rect x="9" y="9" width="6" height="6"/>',
    '<path d="M15 2v2"/>',
    '<path d="M15 20v2"/>',
    '<path d="M2 15h2"/>',
    '<path d="M2 9h2"/>',
    '<path d="M20 15h2"/>',
    '<path d="M20 9h2"/>',
    '<path d="M9 2v2"/>',
    '<path d="M9 20v2"/>',
  ],

  // box — Fallback fuer alles andere
  other: [
    '<path d="M21 8a2 2 0 0 0-1-1.73l-7-4a2 2 0 0 0-2 0l-7 4A2 2 0 0 0 3 8v8a2 2 0 0 0 1 1.73l7 4a2 2 0 0 0 2 0l7-4A2 2 0 0 0 21 16Z"/>',
    '<path d="m3.3 7 8.7 5 8.7-5"/>',
    '<path d="M12 22V12"/>',
  ],

  // square-stack — gestapelte Quadrate
  portGroups: [
    '<path d="M4 10c-1.1 0-2-.9-2-2V4c0-1.1.9-2 2-2h4c1.1 0 2 .9 2 2"/>',
    '<path d="M14 4c-1.1 0-2-.9-2-2"/>',
    '<rect width="12" height="12" x="8" y="8" rx="2"/>',
  ],

  // user-cog — Lucide MIT (Rollen / Berechtigungen)
  roles: [
    '<circle cx="18" cy="15" r="3"/>',
    '<path d="M18 12v-1.5"/>',
    '<path d="M18 21v-1.5"/>',
    '<path d="m15.4 16.5-.87-.5"/>',
    '<path d="m21.47 13.5-.87-.5"/>',
    '<path d="m15.4 13.5-.87.5"/>',
    '<path d="m21.47 16.5-.87.5"/>',
    '<path d="M13 21v-2a4 4 0 0 0-4-4H5a4 4 0 0 0-4 4v2"/>',
    '<circle cx="9" cy="7" r="4"/>',
  ],

  // shield-check — Rollen & ACL
  acl: [
    '<path d="M20 13c0 5-3.5 7.5-7.66 8.95a1 1 0 0 1-.67-.01C7.5 20.5 4 18 4 13V6a1 1 0 0 1 1-1c2 0 4.5-1.2 6.24-2.72a1.17 1.17 0 0 1 1.52 0C14.51 3.81 17 5 19 5a1 1 0 0 1 1 1z"/>',
    '<path d="m9 12 2 2 4-4"/>',
  ],

  // users — Benutzer
  users: [
    '<path d="M16 21v-2a4 4 0 0 0-4-4H6a4 4 0 0 0-4 4v2"/>',
    '<circle cx="9" cy="7" r="4"/>',
    '<path d="M22 21v-2a4 4 0 0 0-3-3.87"/>',
    '<path d="M16 3.13a4 4 0 0 1 0 7.75"/>',
  ],

  // id-card — Identity (Provider-Setup)
  identity: [
    '<path d="M16 10h2"/>',
    '<path d="M16 14h2"/>',
    '<path d="M6.17 15a3 3 0 0 1 5.66 0"/>',
    '<circle cx="9" cy="11" r="2"/>',
    '<rect x="2" y="5" width="20" height="14" rx="2"/>',
  ],

  // key-round (Lucide) — API Keys
  "api-key": [
    '<path d="M2.586 17.414A2 2 0 0 0 2 18.828V21a1 1 0 0 0 1 1h3a1 1 0 0 0 1-1v-1a1 1 0 0 0 1-1h1a1 1 0 0 0 1-1v-1.172a2 2 0 0 0-.586-1.414L8.414 14"/>',
    '<circle cx="15" cy="9" r="5"/>',
  ],

  // globe — DNS
  dns: [
    '<circle cx="12" cy="12" r="10"/>',
    '<path d="M12 2a14.5 14.5 0 0 0 0 20 14.5 14.5 0 0 0 0-20"/>',
    '<path d="M2 12h20"/>',
  ],

  // flame — Firewall
  firewall: [
    '<path d="M8.5 14.5A2.5 2.5 0 0 0 11 12c0-1.38-.5-2-1-3-1.072-2.143-.224-4.054 2-6 .5 2.5 2 4.9 4 6.5 2 1.6 3 3.5 3 5.5a7 7 0 1 1-14 0c0-1.153.433-2.294 1-3a2.5 2.5 0 0 0 2.5 2.5z"/>',
  ],

  // clipboard-list — Audit-Log
  audit: [
    '<rect width="8" height="4" x="8" y="2" rx="1" ry="1"/>',
    '<path d="M16 4h2a2 2 0 0 1 2 2v14a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2V6a2 2 0 0 1 2-2h2"/>',
    '<path d="M12 11h4"/>',
    '<path d="M12 16h4"/>',
    '<path d="M8 11h.01"/>',
    '<path d="M8 16h.01"/>',
  ],

  // external-link — öffnet in neuem Tab
  "external-link": [
    '<path d="M15 3h6v6"/>',
    '<path d="M10 14 21 3"/>',
    '<path d="M18 13v6a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V8a2 2 0 0 1 2-2h6"/>',
  ],

  // sun — Tagesmodus
  sun: [
    '<circle cx="12" cy="12" r="4"/>',
    '<path d="M12 2v2"/>',
    '<path d="M12 20v2"/>',
    '<path d="m4.93 4.93 1.41 1.41"/>',
    '<path d="m17.66 17.66 1.41 1.41"/>',
    '<path d="M2 12h2"/>',
    '<path d="M20 12h2"/>',
    '<path d="m6.34 17.66-1.41 1.41"/>',
    '<path d="m19.07 4.93-1.41 1.41"/>',
  ],

  // moon — Nachtmodus
  moon: [
    '<path d="M12 3a6 6 0 0 0 9 9 9 9 0 1 1-9-9Z"/>',
  ],

  // settings — Zahnrad
  settings: [
    '<path d="M12.22 2h-.44a2 2 0 0 0-2 2v.18a2 2 0 0 1-1 1.73l-.43.25a2 2 0 0 1-2 0l-.15-.08a2 2 0 0 0-2.73.73l-.22.38a2 2 0 0 0 .73 2.73l.15.1a2 2 0 0 1 1 1.72v.51a2 2 0 0 1-1 1.74l-.15.09a2 2 0 0 0-.73 2.73l.22.38a2 2 0 0 0 2.73.73l.15-.08a2 2 0 0 1 2 0l.43.25a2 2 0 0 1 1 1.73V20a2 2 0 0 0 2 2h.44a2 2 0 0 0 2-2v-.18a2 2 0 0 1 1-1.73l.43-.25a2 2 0 0 1 2 0l.15.08a2 2 0 0 0 2.73-.73l.22-.39a2 2 0 0 0-.73-2.73l-.15-.08a2 2 0 0 1-1-1.74v-.5a2 2 0 0 1 1-1.74l.15-.09a2 2 0 0 0 .73-2.73l-.22-.38a2 2 0 0 0-2.73-.73l-.15.08a2 2 0 0 1-2 0l-.43-.25a2 2 0 0 1-1-1.73V4a2 2 0 0 0-2-2z"/>',
    '<circle cx="12" cy="12" r="3"/>',
  ],

  // eye — Passwort im Klartext anzeigen (Lucide MIT)
  eye: [
    '<path d="M2 12s3-7 10-7 10 7 10 7-3 7-10 7-10-7-10-7Z"/>',
    '<circle cx="12" cy="12" r="3"/>',
  ],

  // eye-off — Passwort wieder maskieren (Lucide MIT)
  "eye-off": [
    '<path d="M9.88 9.88a3 3 0 1 0 4.24 4.24"/>',
    '<path d="M10.73 5.08A10.43 10.43 0 0 1 12 5c7 0 10 7 10 7a13.16 13.16 0 0 1-1.67 2.68"/>',
    '<path d="M6.61 6.61A13.526 13.526 0 0 0 2 12s3 7 10 7a9.74 9.74 0 0 0 5.39-1.61"/>',
    '<line x1="2" x2="22" y1="2" y2="22"/>',
  ],

  // copy — In die Zwischenablage kopieren (Lucide MIT)
  copy: [
    '<rect width="14" height="14" x="8" y="8" rx="2" ry="2"/>',
    '<path d="M4 16c-1.1 0-2-.9-2-2V4c0-1.1.9-2 2-2h10c1.1 0 2 .9 2 2"/>',
  ],

  // check — Bestätigt / kopiert (Lucide MIT)
  check: [
    '<path d="M20 6 9 17l-5-5"/>',
  ],

  // link — Freigabe-Werkzeug im Atlas-View (Lucide "link", MIT)
  link: [
    '<path d="M10 13a5 5 0 0 0 7.54.54l3-3a5 5 0 0 0-7.07-7.07l-1.72 1.71"/>',
    '<path d="M14 11a5 5 0 0 0-7.54-.54l-3 3a5 5 0 0 0 7.07 7.07l1.71-1.71"/>',
  ],

  // unlink — Entzugs-Werkzeug im Atlas-View (Lucide "unlink", MIT)
  unlink: [
    '<path d="m18.84 12.25 1.72-1.71h-.02a5.004 5.004 0 0 0-.12-7.07 5.006 5.006 0 0 0-6.95 0l-1.72 1.71"/>',
    '<path d="m5.17 11.75-1.71 1.71a5.004 5.004 0 0 0 .12 7.07 5.006 5.006 0 0 0 6.95 0l1.71-1.71"/>',
    '<line x1="8" x2="8" y1="2" y2="5"/>',
    '<line x1="2" x2="5" y1="8" y2="8"/>',
    '<line x1="16" x2="16" y1="19" y2="22"/>',
    '<line x1="19" x2="22" y1="16" y2="16"/>',
  ],

  // activity — Puls-Linie für den Netzwerk-Diagnose-Trigger auf Atlas, ADR-0025 (Lucide "activity", MIT)
  activity: [
    '<path d="M22 12h-4l-3 9L9 3l-3 9H2"/>',
  ],

  // more — opens the row menu (ActionMenu). Lucide "ellipsis", MIT.
  more: [
    '<circle cx="12" cy="12" r="1"/>',
    '<circle cx="19" cy="12" r="1"/>',
    '<circle cx="5" cy="12" r="1"/>',
  ],

  // alert — something needs a look (dashboard). Lucide "triangle-alert", MIT.
  alert: [
    '<path d="m21.73 18-8-14a2 2 0 0 0-3.48 0l-8 14A2 2 0 0 0 4 21h16a2 2 0 0 0 1.73-3"/>',
    '<path d="M12 9v4"/>',
    '<path d="M12 17h.01"/>',
  ],

  // clock — Reservierungsfenster/Restlaufzeit (#72). Lucide "clock", MIT.
  clock: [
    '<circle cx="12" cy="12" r="9"/>',
    '<path d="M12 7v5l3.5 2"/>',
  ],

  // mail — Kontaktlink zum aktuellen Slot-Inhaber (#72). Lucide "mail", MIT.
  mail: [
    '<rect x="2" y="4" width="20" height="16" rx="2"/>',
    '<path d="m2.5 6.5 8.6 5.7a2 2 0 0 0 2.2 0l8.7-5.7"/>',
  ],

  // atlas — Kreise-in-Kreisen-Sinnbild für den Atlas-View (Lucide "orbit", MIT)
  atlas: [
    '<circle cx="12" cy="12" r="3"/>',
    '<circle cx="19" cy="5" r="2"/>',
    '<circle cx="5" cy="19" r="2"/>',
    '<path d="M10.4 21.9a10 10 0 0 0 9.941-15.416"/>',
    '<path d="M13.5 2.1a10 10 0 0 0-9.841 15.416"/>',
  ],
};

export const Icon = defineComponent({
  name: "Icon",
  props: {
    name: { type: String, required: true },
    size: { type: Number, default: 18 },
  },
  setup(props) {
    return () => {
      const paths = PATHS[props.name];
      if (!paths) {
        // Sichtbarer Fallback — leeres Quadrat, nicht unsichtbar.
        // Verhindert Layout-Shift wenn jemand einen Tippfehler im name macht.
        return h("span", {
          class: "icon icon-missing",
          style: { width: props.size + "px", height: props.size + "px" },
          title: "icon missing: " + props.name,
        });
      }
      return h("svg", {
        class: "icon",
        xmlns: "http://www.w3.org/2000/svg",
        width: props.size,
        height: props.size,
        viewBox: "0 0 24 24",
        fill: "none",
        stroke: "currentColor",
        "stroke-width": "1.6",
        "stroke-linecap": "round",
        "stroke-linejoin": "round",
        innerHTML: paths.join(""),
      });
    };
  },
});
