# Rilevamento Caduta / Sicurezza Pilota per MOTO-HUB — Proposta a Fasi

> Documento di lavoro per condividere l'architettura proposta con la community e il maintainer di MOTO-HUB prima di introdurre qualsiasi azione automatica di emergenza.

## Perché procedere per fasi

Una funzione di rilevamento caduta in moto è delicata per due motivi opposti:
- **Falsi positivi** (buche, dossi, vibrazioni al manubrio, telefono che cade in tasca da fermo): se scatta quando non serve, il pilota la spegne subito o fa preoccupare inutilmente i contatti di emergenza.
- **Falsa sicurezza e responsabilità**: un'app su smartphone non sostituisce un sistema certificato eCall o un gilet airbag, e i permessi Android per SMS/chiamate automatiche (`SEND_SMS`, `CALL_PHONE`) sono soggetti a restrizioni rigide su Google Play.

Per questo il progetto è diviso in **3 fasi progressive**, tutte opzionali (disattivate di default).

---

## Fase 1 — Motore di rilevamento e raccolta telemetria in modalità *Dry-Run* (pronta per test su strada)

**Obiettivo:** raccogliere dati reali in moto (telefono in tasca vs supporto al manubrio) e verificare **zero falsi positivi** prima di inviare qualsiasi messaggio o chiamata.

### Come funziona
1. **Disarmato da fermo (`DISARMED`)**: il rilevatore si arma automaticamente solo quando la velocità GPS raggiunge almeno **15 km/h** — far cadere il telefono in garage o in tasca da fermo non attiva mai nulla.
2. **Rilevamento impatto (`ARMED` → `POTENTIAL_IMPACT`)**: legge accelerazione lineare (senza gravità), giroscopio e vettore gravità (variazione di inclinazione) a frequenza di gioco (~25–50 Hz). Soglie selezionabili: `High (3.0g)`, `Medium (4.0g, default)`, `Low (5.5g)`.
3. **Verifica di immobilità post-impatto (12 s)**:
   - Se dopo 2 s di assestamento la moto continua a muoversi (`velocità ≥ 10 km/h` oppure movimento sostenuto), l'evento viene **archiviato automaticamente come buca/dosso** senza disturbare il pilota.
   - Solo se il veicolo resta fermo (`< 5 km/h` e bassa accelerazione per 12 s) parte il check-in.
4. **Check-in locale *dry-run* (30 s)**:
   - Mostra una notifica locale ad alta priorità con il pulsante **"I'm OK (cancel)"**.
   - **Nessun SMS e nessuna chiamata** partono in Fase 1: se il timer scade viene scritto solo un evento `DRY_RUN_WOULD_ALERT` nel log con picco G, rotazione giroscopio, variazione inclinazione e coordinate GPS.

### Dati raccolti durante ogni giro
- **Nel log applicativo** (tag `[CRASH]`): riepilogo ogni 5 minuti e a fine sessione con `maxAccelG`, `maxGyroDps`, conteggio picchi `>2g / >3g / >4g`, impatti scartati e check-in.
- **File esportabile CSV** (`motohub-crash-telemetry.csv`, condivisibile direttamente da *Impostazioni → Diagnostica → Safety Lab*): ogni buca rilevante (`≥ 2.5g`) ed evento di stato con timestamp, modalità (`Mirroring`/`Android Auto`), posizione telefono (`POCKET`/`HANDLEBAR`), soglia, accelerazione, giroscopio, tilt, velocità e coordinate GPS.
- **Nessun nuovo permesso Android richiesto** (usa i sensori standard e il GPS già autorizzato dall'app).

---

## Fase 2 — Coesistenza e integrazioni con ecosistemi dedicati (In&Motion, Liberty Rider, ecc.)

Chi utilizza già soluzioni dedicate alla sicurezza moto — come **Liberty Rider** o i gilet/giacche airbag **In&Motion** (*My In&box*) — dispone già di algoritmi tarati su milioni di km e centrali operative dedicate (eCall).

Poiché *My In&box* e *Liberty Rider* non espongono attualmente SDK pubblici per far scattare la loro chiamata d'emergenza da app terze (e il collegamento BLE dell'In&box resta esclusivo della sua app), in Fase 2 si può integrare un supporto pulito e non invasivo:
- **Avvio / promemoria automatico alla connessione moto**: quando MOTO-HUB si connette al T-Box, può opzionalmente avviare l'app companion scelta (es. *My In&box* o *Liberty Rider*) o ricordare al pilota di verificare il collegamento del gilet prima di partire.
- **Disattivazione automatica del rilevatore interno** se il pilota preferisce delegare l'allerta all'app dedicata, evitando doppi allarmi.

---

## Fase 3 — Canali di notifica emergenza pluggable (solo dopo validazione su strada e accordo col maintainer)

Una volta confermata l'assenza di falsi positivi sui dati reali di Fase 1 (su più moto, telefoni e supporti) e concordato l'approccio con il maintainer:
- Interfaccia modulare `EmergencyAlertChannel` con avviso esplicito *best-effort* al momento dell'attivazione.
- **Canale Play-safe (rete dati)**: invio automatico link posizione GPS (`https://maps.google.com/?q=lat,lon`) via Telegram Bot / ntfy / webhook configurato dal pilota (nessun permesso `SEND_SMS`/`CALL_PHONE`).
- **Canale nativo offline (SMS + chiamata automatica)**: `SEND_SMS` ai contatti preferiti con coordinate GPS + chiamata `CALL_PHONE` al contatto primario — utile soprattutto in montagna senza copertura dati, valutando con il maintainer se includerlo solo nella build GitHub/sideload o in un modulo separato.

---

## Come partecipare ai test di Fase 1

1. Apri **Impostazioni → Diagnostica → Safety Lab · Phase 1 Dry-Run**.
2. Attiva **Crash detection telemetry (dry-run)**, scegli **Phone placement** (*Jacket / pocket* oppure *Handlebar mount*) e lascia la sensibilità su **Medium (4.0g)**.
3. Prima di partire puoi premere **Test check-in** a moto ferma per verificare la notifica locale e il pulsante di annullamento.
4. Dopo qualche giro normale (città, statali, buche, dossi), premi **Share CSV** e condividi il file (o il riepilogo `[CRASH]` dal log) indicando moto, tipo di supporto e se ci sono stati falsi allarmi.
