// ============================================================================
//  protocolo_seguro.h  -  Protocolo v3 "Alarma de Pique IoT"
//  ---------------------------------------------------------------------------
//  Trama (una línea de texto terminada en '\n' sobre el puerto serie Bluetooth):
//
//      v3|SID|SEQ|CIFRADO_HEX|MAC_HEX
//
//    SID          id de sesión (8 hex). 00000000 solo en el HELLO inicial.
//    SEQ          contador decimal, estrictamente creciente (anti-replay).
//    CIFRADO_HEX  "TIPO|VALOR" cifrado con SipHash-2-4 en modo contador (CTR).
//    MAC_HEX      SipHash-2-4(K_MAC, "v3|SID|SEQ|CIFRADO_HEX" + dirección)
//                 (16 hex = 64 bits). Encrypt-then-MAC.
//
//  Dirección: 'A' = App/Consola -> Nodo ; 'N' = Nodo -> App/Consola.
//  Se incluye en el MAC y en el nonce para que una trama no pueda "rebotarse".
//
//  Mismo algoritmo, byte a byte, que ProtocoloSeguro.kt en la app Android.
//  ISO/IEC 27001:2022 A.8.24 (uso de criptografía) / ISO/IEC 27400 (IoT).
// ============================================================================
#ifndef PROTOCOLO_SEGURO_H
#define PROTOCOLO_SEGURO_H

#include <stdint.h>
#include <string.h>
#include <stdlib.h>

// Claves de sesión: NO están escritas en el código. Se derivan de la clave maestra del
// nodo (16 bytes aleatorios generados en el primer encendido y guardados en la EEPROM)
// con ps_configurarClave(). La app deriva las mismas a partir de la clave que ingresa
// el administrador (ProtocoloSeguro.configurarClave).
static uint8_t K_ENC[16];
static uint8_t K_MAC[16];

#define PS_MAX_PLANO   48   // bytes máximos de "TIPO|VALOR"
#define PS_MAX_TRAMA  150   // caracteres máximos de una trama (sin '\n')

// ---------------------------------------------------------------- SipHash-2-4
#define PS_ROTL(x, b) (uint64_t)(((x) << (b)) | ((x) >> (64 - (b))))
#define PS_SIPROUND                                                    \
  do {                                                                 \
    v0 += v1; v1 = PS_ROTL(v1, 13); v1 ^= v0; v0 = PS_ROTL(v0, 32);    \
    v2 += v3; v3 = PS_ROTL(v3, 16); v3 ^= v2;                          \
    v0 += v3; v3 = PS_ROTL(v3, 21); v3 ^= v0;                          \
    v2 += v1; v1 = PS_ROTL(v1, 17); v1 ^= v2; v2 = PS_ROTL(v2, 32);    \
  } while (0)

static uint64_t ps_le64(const uint8_t *p) {
  uint64_t r = 0;
  for (int8_t i = 7; i >= 0; i--) r = (r << 8) | p[i];
  return r;
}

static uint64_t siphash24(const uint8_t key[16], const uint8_t *m, uint16_t len) {
  uint64_t k0 = ps_le64(key), k1 = ps_le64(key + 8);
  uint64_t v0 = 0x736f6d6570736575ULL ^ k0;
  uint64_t v1 = 0x646f72616e646f6dULL ^ k1;
  uint64_t v2 = 0x6c7967656e657261ULL ^ k0;
  uint64_t v3 = 0x7465646279746573ULL ^ k1;
  uint16_t bloques = len / 8;
  for (uint16_t b = 0; b < bloques; b++) {
    uint64_t mi = ps_le64(m + 8 * b);
    v3 ^= mi; PS_SIPROUND; PS_SIPROUND; v0 ^= mi;
  }
  uint64_t ult = ((uint64_t)len) << 56;
  uint8_t resto = len & 7;
  for (uint8_t i = 0; i < resto; i++) ult |= ((uint64_t)m[8 * bloques + i]) << (8 * i);
  v3 ^= ult; PS_SIPROUND; PS_SIPROUND; v0 ^= ult;
  v2 ^= 0xff;
  PS_SIPROUND; PS_SIPROUND; PS_SIPROUND; PS_SIPROUND;
  return v0 ^ v1 ^ v2 ^ v3;
}

// K = SipHash(maestra, "ETQ0") | SipHash(maestra, "ETQ1")  (cada salida de 8 bytes, little-endian)
static void ps_derivar(const uint8_t maestra[16], const char *etq, uint8_t out[16]) {
  uint8_t m[4];
  memcpy(m, etq, 3);
  for (uint8_t j = 0; j < 2; j++) {
    m[3] = (uint8_t)('0' + j);
    uint64_t h = siphash24(maestra, m, 4);
    for (uint8_t i = 0; i < 8; i++) out[j * 8 + i] = (uint8_t)(h >> (8 * i));
  }
}

static void ps_configurarClave(const uint8_t maestra[16]) {
  ps_derivar(maestra, "ENC", K_ENC);
  ps_derivar(maestra, "MAC", K_MAC);
}

// ------------------------------------------------------------- utilidades hex
static const char PS_HEX[] = "0123456789ABCDEF";

static int8_t ps_valHex(char c) {
  if (c >= '0' && c <= '9') return c - '0';
  if (c >= 'A' && c <= 'F') return c - 'A' + 10;
  if (c >= 'a' && c <= 'f') return c - 'a' + 10;
  return -1;
}

// Escribe n como 'digitos' caracteres hex en dst (sin terminador).
static void ps_hexU(char *dst, uint64_t n, uint8_t digitos) {
  for (int8_t i = digitos - 1; i >= 0; i--) { dst[i] = PS_HEX[n & 0xF]; n >>= 4; }
}

// ---------------------------------------------------- cifrado CTR (XOR flujo)
// Bloque de keystream i = SipHash(K_ENC, sid[4 BE] | seq[4 BE] | dir | i)
static void ps_ctr(uint8_t *datos, uint8_t len, uint32_t sid, uint32_t seq, char dir) {
  uint8_t nonce[10];
  nonce[0] = sid >> 24; nonce[1] = sid >> 16; nonce[2] = sid >> 8; nonce[3] = sid;
  nonce[4] = seq >> 24; nonce[5] = seq >> 16; nonce[6] = seq >> 8; nonce[7] = seq;
  nonce[8] = (uint8_t)dir;
  uint64_t ks = 0;
  for (uint8_t i = 0; i < len; i++) {
    if ((i & 7) == 0) { nonce[9] = i / 8; ks = siphash24(K_ENC, nonce, 10); }
    datos[i] ^= (uint8_t)(ks >> (8 * (i & 7)));
  }
}

// --------------------------------------------------------------- construcción
// Arma la trama en 'out' (terminada en '\0'). Devuelve su largo o 0 si error.
static uint16_t ps_construir(char *out, uint32_t sid, uint32_t seq, char dir,
                             const char *plano) {
  uint8_t len = (uint8_t)strlen(plano);
  if (len == 0 || len > PS_MAX_PLANO) return 0;
  uint8_t buf[PS_MAX_PLANO];
  memcpy(buf, plano, len);
  ps_ctr(buf, len, sid, seq, dir);

  uint16_t p = 0;
  out[p++] = 'v'; out[p++] = '3'; out[p++] = '|';
  ps_hexU(out + p, sid, 8); p += 8;
  out[p++] = '|';
  char tmp[11]; uint8_t t = 0; uint32_t s = seq;
  do { tmp[t++] = '0' + (s % 10); s /= 10; } while (s);
  while (t) out[p++] = tmp[--t];
  out[p++] = '|';
  for (uint8_t i = 0; i < len; i++) { out[p++] = PS_HEX[buf[i] >> 4]; out[p++] = PS_HEX[buf[i] & 0xF]; }
  // MAC sobre la cabecera + dirección (se agrega temporalmente y se reemplaza)
  out[p] = dir;
  uint64_t mac = siphash24(K_MAC, (const uint8_t *)out, p + 1);
  out[p++] = '|';
  ps_hexU(out + p, mac, 16); p += 16;
  out[p] = '\0';
  return p;
}

// ---------------------------------------------------------------- validación
enum PsResultado {
  PS_OK = 0, PS_FORMATO, PS_MAC, PS_LARGO
};

// Valida MAC y descifra. NO verifica sesión ni secuencia (eso lo hace quien llama).
// 'linea' se modifica (se usa como buffer). 'plano' recibe "TIPO|VALOR\0".
static PsResultado ps_abrir(char *linea, char dirEsperada, uint32_t *sid,
                            uint32_t *seq, char *plano) {
  uint16_t n = strlen(linea);
  while (n && (linea[n - 1] == '\r' || linea[n - 1] == ' ')) linea[--n] = '\0';
  if (n < 3 + 8 + 1 + 1 + 1 + 2 + 1 + 16 || n > PS_MAX_TRAMA) return PS_LARGO;
  if (linea[0] != 'v' || linea[1] != '3' || linea[2] != '|' || linea[11] != '|') return PS_FORMATO;
  uint16_t barraMac = n - 17;
  if (linea[barraMac] != '|') return PS_FORMATO;

  // SID
  uint32_t s = 0;
  for (uint8_t i = 3; i < 11; i++) { int8_t v = ps_valHex(linea[i]); if (v < 0) return PS_FORMATO; s = (s << 4) | v; }
  // SEQ
  uint16_t p = 12; uint32_t q = 0; uint8_t dig = 0;
  while (p < barraMac && linea[p] != '|') {
    if (linea[p] < '0' || linea[p] > '9' || ++dig > 10) return PS_FORMATO;
    q = q * 10 + (linea[p] - '0'); p++;
  }
  if (dig == 0 || linea[p] != '|') return PS_FORMATO;
  uint16_t iniCif = p + 1;
  uint16_t largoHex = barraMac - iniCif;
  if (largoHex == 0 || (largoHex & 1) || largoHex / 2 > PS_MAX_PLANO) return PS_FORMATO;
  // MAC recibido
  uint64_t macRx = 0;
  for (uint16_t i = barraMac + 1; i < n; i++) { int8_t v = ps_valHex(linea[i]); if (v < 0) return PS_FORMATO; macRx = (macRx << 4) | (uint8_t)v; }
  // MAC calculado (cabecera + dirección esperada)
  char guardado = linea[barraMac];
  linea[barraMac] = dirEsperada;
  uint64_t macCalc = siphash24(K_MAC, (const uint8_t *)linea, barraMac + 1);
  linea[barraMac] = guardado;
  // comparación en tiempo constante
  uint64_t dif = macRx ^ macCalc; uint8_t acum = 0;
  for (uint8_t i = 0; i < 8; i++) acum |= (uint8_t)(dif >> (8 * i));
  if (acum != 0) return PS_MAC;

  uint8_t len = largoHex / 2;
  for (uint8_t i = 0; i < len; i++) {
    int8_t a = ps_valHex(linea[iniCif + 2 * i]), b = ps_valHex(linea[iniCif + 2 * i + 1]);
    if (a < 0 || b < 0) return PS_FORMATO;
    plano[i] = (char)((a << 4) | b);
  }
  ps_ctr((uint8_t *)plano, len, s, q, dirEsperada);
  plano[len] = '\0';
  for (uint8_t i = 0; i < len; i++) if (plano[i] < 32 || plano[i] > 126) return PS_FORMATO;
  *sid = s; *seq = q;
  return PS_OK;
}

#endif
