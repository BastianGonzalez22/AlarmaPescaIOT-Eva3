#include <SoftwareSerial.h>
#include <EEPROM.h>
#if defined(__AVR__)
#include <avr/sleep.h>
#include <avr/power.h>
#endif
#include "protocolo_seguro.h"


const uint8_t PIN_BT_RX      = 10;  
const uint8_t PIN_BT_TX      = 11;   
const uint8_t PIN_BT_STATE   = 4;
const uint8_t PIN_INCLINACION = 2;
const uint8_t PIN_VIBRACION  = 3;
const uint8_t PIN_LED        = 7;
const uint8_t PIN_BUZZER     = 6;

#define USAR_SW420       0      
                                
#define USAR_PIN_STATE   0     
#define INCLINADO_NIVEL  HIGH  
#define DEBUG_USB        1      


const unsigned long PERIODO_LECTURA_MS   = 250;   
const unsigned long LATIDO_MS            = 2000;  
const unsigned long MIN_ENTRE_ENVIOS_MS  = 250;  
const unsigned long TIMEOUT_APP_MS       = 10000; 
const unsigned long REINTENTO_EVT_MS     = 1500;  
const unsigned long DURACION_BUZZER_MS   = 3000;
const unsigned long DURACION_TEST_LED_MS = 2000;
const unsigned long ESPERA_ENTRE_PIQUES_MS = 5000;

SoftwareSerial bt(PIN_BT_RX, PIN_BT_TX);


volatile uint16_t pulsosVibracion = 0;
bool inclinado = false;
uint8_t vibracion = 0;      
uint8_t umbral = 60;         
bool pique = false;


bool ledAlarma = false;
bool buzzerOn = false;
unsigned long buzzerHasta = 0;
unsigned long testLedHasta = 0;
unsigned long ultimoPique = 0;


uint32_t sesion = 0;         
uint32_t txSeq = 0;
uint32_t ultimoRx = 0;
unsigned long ultimoRxValidoMs = 0;
uint16_t bootId = 0;          
uint16_t tramasRechazadas = 0;


const uint8_t CAPACIDAD_COLA = 32;
struct Evento { uint16_t id; uint32_t t; uint8_t tipo; };
Evento cola[CAPACIDAD_COLA];
uint8_t colaIni = 0, colaCant = 0;
uint16_t siguienteIdEvento = 1;
uint16_t eventosPerdidos = 0;  
unsigned long ultimoEnvioEvt = 0;
const uint8_t EVT_PIQUE = 1, EVT_REINICIO = 2;


char lineaRx[PS_MAX_TRAMA + 2];
uint8_t largoRx = 0;
bool descartando = false;
char tramaTx[PS_MAX_TRAMA + 2];

unsigned long ultimaLectura = 0, ultimoEnvio = 0, ultimoLatido = 0;
uint8_t ultVibEnviada = 255; bool ultIncEnviada = false, ultPiqueEnviado = false;
bool ultLedEnviado = false, ultBuzEnviado = false;

#if DEBUG_USB
#define LOG(x) Serial.println(x)
#define LOG2(a, b) do { Serial.print(a); Serial.println(b); } while (0)
#else
#define LOG(x)
#define LOG2(a, b)
#endif

// ======================================================================
void isrVibracion() { if (pulsosVibracion < 1000) pulsosVibracion++; }

uint32_t aleatorio32() {
 
  static uint32_t contador = 0;
  uint8_t semilla[16];
  for (uint8_t i = 0; i < 12; i++) semilla[i] = (uint8_t)(analogRead(A0 + (i % 6)) ^ (micros() >> (i % 8)));
  uint32_t c = ++contador;
  memcpy(semilla + 12, &c, 4);
  uint32_t r;
  do { r = (uint32_t)siphash24(K_MAC, semilla, 16); semilla[0]++; } while (r == 0);
  return r;
}

void cargarConfiguracion() {

  if (EEPROM.read(0) == 0xA5) {
    uint8_t u = EEPROM.read(1);
    if (u <= 100) umbral = u;
  }
}

// Clave maestra del nodo en EEPROM (dir. 2 = marca 0x5C, dir. 3..18 = 16 bytes).
// Se genera al azar la primera vez; nunca se envía por Bluetooth: solo se muestra por USB.
const int EE_CLAVE_MARCA = 2;
const int EE_CLAVE = 3;

void cargarClaveNodo() {
  uint8_t maestra[16];
  if (EEPROM.read(EE_CLAVE_MARCA) != 0x5C) {
    for (uint8_t i = 0; i < 16; i += 4) {
      uint32_t r = aleatorio32();
      memcpy(maestra + i, &r, 4);
    }
    for (uint8_t i = 0; i < 16; i++) EEPROM.update(EE_CLAVE + i, maestra[i]);
    EEPROM.update(EE_CLAVE_MARCA, 0x5C);
  }
  for (uint8_t i = 0; i < 16; i++) maestra[i] = EEPROM.read(EE_CLAVE + i);
  ps_configurarClave(maestra);
  Serial.print(F("Clave del nodo (ingresar en la app como ADMINISTRADOR): "));
  for (uint8_t i = 0; i < 16; i++) {
    if (i > 0 && i % 2 == 0) Serial.print('-');
    if (maestra[i] < 16) Serial.print('0');
    Serial.print(maestra[i], HEX);
  }
  Serial.println();
  memset(maestra, 0, sizeof(maestra));
}

void guardarUmbral(uint8_t u) {
  EEPROM.update(0, 0xA5);
  EEPROM.update(1, u);     
}


void encolarEvento(uint8_t tipo) {
  if (colaCant == CAPACIDAD_COLA) {           
    colaIni = (colaIni + 1) % CAPACIDAD_COLA;
    colaCant--;
    eventosPerdidos++;
  }
  uint8_t pos = (colaIni + colaCant) % CAPACIDAD_COLA;
  cola[pos].id = siguienteIdEvento++;
  cola[pos].t = millis();
  cola[pos].tipo = tipo;
  colaCant++;
  ultimoEnvioEvt = 0;                         
  LOG2(F("Evento encolado. Pendientes: "), colaCant);
}

void confirmarEvento(uint16_t boot, uint16_t id) {
  if (boot != bootId) return;
  for (uint8_t i = 0; i < colaCant; i++) {
    uint8_t pos = (colaIni + i) % CAPACIDAD_COLA;
    if (cola[pos].id == id) {
      
      for (uint8_t j = i; j + 1 < colaCant; j++) {
        cola[(colaIni + j) % CAPACIDAD_COLA] = cola[(colaIni + j + 1) % CAPACIDAD_COLA];
      }
      colaCant--;
      LOG2(F("Evento confirmado por la app. Pendientes: "), colaCant);
      return;
    }
  }
}


bool enlaceActivo() {
  if (sesion == 0) return false;
#if USAR_PIN_STATE
  if (digitalRead(PIN_BT_STATE) == LOW) return false;
#endif
  return (millis() - ultimoRxValidoMs) < TIMEOUT_APP_MS;
}

void enviar(const char *tipo, const char *valor) {
  if (sesion == 0) return;
  char plano[PS_MAX_PLANO + 1];
  snprintf(plano, sizeof(plano), "%s|%s", tipo, valor);
  txSeq++;
  if (ps_construir(tramaTx, sesion, txSeq, 'N', plano) == 0) return;
  bt.print(tramaTx);
  bt.print('\n');
}

void enviarTelemetria() {
  char v[28];
  snprintf(v, sizeof(v), "%d;%d;%d;%d;%d;%d", inclinado ? 1 : 0, vibracion, pique ? 1 : 0,
           (ledAlarma || (long)(testLedHasta - millis()) > 0) ? 1 : 0, buzzerOn ? 1 : 0, umbral);
  enviar("SENSOR", v);
  ultVibEnviada = vibracion; ultIncEnviada = inclinado; ultPiqueEnviado = pique;
  ultLedEnviado = ledAlarma; ultBuzEnviado = buzzerOn;
  ultimoEnvio = ultimoLatido = millis();
}

void enviarEventoPendiente() {
  if (colaCant == 0 || !enlaceActivo()) return;
  if (ultimoEnvioEvt != 0 && millis() - ultimoEnvioEvt < REINTENTO_EVT_MS) return;
  Evento &e = cola[colaIni];
  char v[36];
  unsigned long edad = (millis() - e.t) / 1000UL;
  snprintf(v, sizeof(v), "%04X;%u;%lu;%s", bootId, e.id, edad,
           e.tipo == EVT_PIQUE ? "PIQUE" : "REINICIO");
  enviar("EVT", v);
  ultimoEnvioEvt = millis();
}


void activarAlarma() {
  ledAlarma = true;
  buzzerOn = true;
  buzzerHasta = millis() + DURACION_BUZZER_MS;
}

void silenciarAlarma() {
  buzzerOn = false;
  ledAlarma = false;
}

void actualizarActuadores() {
  unsigned long ahora = millis();
  if (buzzerOn && (long)(ahora - buzzerHasta) >= 0) buzzerOn = false;
  if (!pique && !buzzerOn) ledAlarma = false;
  
  static bool sonando = false;
  if (buzzerOn != sonando) {
    sonando = buzzerOn;
    if (buzzerOn) tone(PIN_BUZZER, 2000); else noTone(PIN_BUZZER);
  }
  digitalWrite(PIN_LED, (ledAlarma || (long)(testLedHasta - ahora) > 0) ? HIGH : LOW);
}


void leerSensores() {
  noInterrupts();
  uint16_t p = pulsosVibracion;
  pulsosVibracion = 0;
  interrupts();
 
  uint16_t inten = p * 10;
  vibracion = inten > 100 ? 100 : inten;
  inclinado = digitalRead(PIN_INCLINACION) == INCLINADO_NIVEL;

#if USAR_SW420
  bool nuevoPique = inclinado || vibracion >= umbral;
#else
  vibracion = 0;
  bool nuevoPique = inclinado;          
#endif
  if (nuevoPique && !pique && (ultimoPique == 0 || millis() - ultimoPique > ESPERA_ENTRE_PIQUES_MS)) {
    ultimoPique = millis();
    activarAlarma();                 
    encolarEvento(EVT_PIQUE);         
    LOG(F("PIQUE detectado"));
  }
  pique = nuevoPique;
}


bool esNonceValido(const char *n) {
  if (strlen(n) != 8) return false;
  for (uint8_t i = 0; i < 8; i++) {
    char c = n[i];
    if (!((c >= '0' && c <= '9') || (c >= 'A' && c <= 'F'))) return false;
  }
  return true;
}

void ejecutarComando(const char *cmd) {
  if (strcmp(cmd, "ACTIVAR_ALARMA") == 0) activarAlarma();
  else if (strcmp(cmd, "SILENCIAR_ALARMA") == 0) silenciarAlarma();
  else if (strcmp(cmd, "TEST_LED") == 0) testLedHasta = millis() + DURACION_TEST_LED_MS;
  else if (strncmp(cmd, "UMBRAL:", 7) == 0) {
   
    const char *n = cmd + 7;
    uint8_t len = strlen(n);
    bool ok = len >= 1 && len <= 3;
    for (uint8_t i = 0; ok && i < len; i++) ok = n[i] >= '0' && n[i] <= '9';
    int u = ok ? atoi(n) : -1;
    if (!ok || u < 0 || u > 100) { enviar("NACK", "UMBRAL_FUERA_DE_RANGO"); return; }
    umbral = (uint8_t)u;
    guardarUmbral(umbral);
  } else {
    enviar("NACK", "DESCONOCIDO");
    return;
  }
  enviar("ACK", cmd);
  enviarTelemetria();
  LOG2(F("Comando ejecutado: "), cmd);
}

void procesarLinea(char *linea) {
  uint32_t sid, seq;
  char plano[PS_MAX_PLANO + 1];
  PsResultado r = ps_abrir(linea, 'A', &sid, &seq, plano);
  if (r != PS_OK) { tramasRechazadas++; LOG2(F("Trama rechazada, codigo "), (int)r); return; }

  char *sep = strchr(plano, '|');
  if (!sep) { tramasRechazadas++; return; }
  *sep = '\0';
  const char *tipo = plano;
  const char *valor = sep + 1;


  if (strcmp(tipo, "HELLO") == 0) {
    if (sid != 0 || !esNonceValido(valor)) { tramasRechazadas++; return; }
    sesion = aleatorio32();
    txSeq = 0;
    ultimoRx = seq;
    ultimoRxValidoMs = millis();
    enviar("HELLO", valor);          
    enviarTelemetria();
    ultimoEnvioEvt = 0;               
    LOG(F("Sesion segura establecida"));
    return;
  }


  if (sesion == 0 || sid != sesion) { tramasRechazadas++; LOG(F("Rechazo: sesion distinta")); return; }
  if (seq <= ultimoRx) { tramasRechazadas++; LOG(F("Rechazo: replay")); return; }
  ultimoRx = seq;
  ultimoRxValidoMs = millis();

  if (strcmp(tipo, "PING") == 0) {
    enviar("PONG", "1");
  } else if (strcmp(tipo, "CMD") == 0) {
    ejecutarComando(valor);
  } else if (strcmp(tipo, "AEV") == 0) {
    
    char *pc = strchr((char *)valor, ';');
    if (pc) {
      *pc = '\0';
      confirmarEvento((uint16_t)strtoul(valor, NULL, 16), (uint16_t)strtoul(pc + 1, NULL, 10));
    }
    ultimoEnvioEvt = 0;            
  }
}

void leerBluetooth() {
  while (bt.available()) {
    char c = bt.read();
    if (c == '\n') {
      if (!descartando && largoRx > 0) {
        lineaRx[largoRx] = '\0';
        procesarLinea(lineaRx);
      }
      largoRx = 0;
      descartando = false;
    } else if (!descartando) {
      if (largoRx < PS_MAX_TRAMA) lineaRx[largoRx++] = c;
      else descartando = true;      
    }
  }
}


void setup() {
  Serial.begin(9600);   // USB: también muestra la clave del nodo (nunca por Bluetooth)
  bt.begin(38400);
  pinMode(PIN_INCLINACION, INPUT_PULLUP);
#if USAR_SW420
  pinMode(PIN_VIBRACION, INPUT);
  attachInterrupt(digitalPinToInterrupt(PIN_VIBRACION), isrVibracion, CHANGE);
#endif
  pinMode(PIN_LED, OUTPUT);
  pinMode(PIN_BUZZER, OUTPUT);
#if USAR_PIN_STATE
  pinMode(PIN_BT_STATE, INPUT);
#endif

  cargarConfiguracion();
  cargarClaveNodo();
  bootId = (uint16_t)aleatorio32();
  if (bootId == 0) bootId = 1;
  encolarEvento(EVT_REINICIO);       

#if defined(__AVR__)

  power_spi_disable();
  power_twi_disable();
#endif

  digitalWrite(PIN_LED, HIGH);
  LOG(F("Prueba 1: buzzer ACTIVO (corriente continua) 1 s"));
  digitalWrite(PIN_BUZZER, HIGH); delay(1000); digitalWrite(PIN_BUZZER, LOW);
  delay(500);
  LOG(F("Prueba 2: buzzer PASIVO (tono 2000 Hz) 1 s"));
  tone(PIN_BUZZER, 2000); delay(1000); noTone(PIN_BUZZER);
  digitalWrite(PIN_LED, LOW);
  LOG(F("Fin prueba buzzer"));
  LOG(F("Nodo Cana IoT v3 listo. Esperando HELLO de la app..."));
}

void loop() {
  unsigned long ahora = millis();

  leerBluetooth();

  if (ahora - ultimaLectura >= PERIODO_LECTURA_MS) {
    ultimaLectura = ahora;
    leerSensores();
  }
  actualizarActuadores();

  if (enlaceActivo()) {
    bool cambio = inclinado != ultIncEnviada || pique != ultPiqueEnviado ||
                  ledAlarma != ultLedEnviado || buzzerOn != ultBuzEnviado ||
                  abs((int)vibracion - (int)ultVibEnviada) >= 5;

    if ((cambio && ahora - ultimoEnvio >= MIN_ENTRE_ENVIOS_MS) || ahora - ultimoLatido >= LATIDO_MS) {
      enviarTelemetria();
    }
    enviarEventoPendiente();
  } else if (sesion != 0 && ahora - ultimoRxValidoMs >= TIMEOUT_APP_MS) {
    
    sesion = 0;
    LOG(F("Enlace perdido: modo sin conexion (eventos en cola)"));
  }

#if defined(__AVR__)
  
  set_sleep_mode(SLEEP_MODE_IDLE);
  sleep_mode();
#endif
}