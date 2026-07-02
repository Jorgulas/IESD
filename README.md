# Walkthrough — IESD trabalho.01: Coordenação de Acesso Concorrente

## O que foi Implementado

### Novos serviços / módulos

| Módulo         | Porta    | Endpoint WSDL                     |
|----------------|----------|-----------------------------------|
| `CSerTPLMAPIM` | —        | interface `LockManager`           |
| `CSerTPLMOPE`  | **8091** | `http://localhost:8091/tplm?wsdl` |
| `CSerTMAPIM`   | —        | interface `TransactionManager`    |
| `CSerTMOPE`    | **8090** | `http://localhost:8090/tm?wsdl`   |

### Ficheiros modificados

| Ficheiro                    | Alteração                                                                |
|-----------------------------|--------------------------------------------------------------------------|
| `isysdvector/pom.xml`       | Adicionados módulos `CSerTPLM` e `CSerTM`                                |
| `CSerDvectorCliOPE/pom.xml` | Adicionadas dependências `CSerDvectorAPIM`, `CSerTMAPIM`, `CSerTPLMAPIM` |
| `DvectorClient.java`        | Reescrito: usa TM+TPLM em vez de file-lock                               |
| `Main.java` (cli)           | Suporte a modo benchmark (`-Dbench.enabled=true`)                        |

### Novos ficheiros (cliente)

- `BenchmarkRunner.java` — medição de TPS com N threads

---

## Arquitectura

```
┌──────────────────┐    begin / commit / abort
│  service.cliente │ ──────────────────────────→  ┌─────────────────────┐
│  (K instâncias)  │                              │  CSerTM             │
│                  │                              │  (Transaction Mgr)  │
│                  │    readLock / writeLock      │  port 8090          │
│                  │ ──────────────────────────→ ┌┴─────────────────────┐
│                  │                             │  CSerTPLM            │
│                  │    read / write             │  (Lock Mgr — 2PL)    │
│                  │ ──────────────────────────→ └┬────────────────────-┘
│                  │                              │  port 8091
└──────────────────┘                              │
                         ZooKeeper                └─── /isos/tm/leader
                         (localhost:2181)              (leader election)

     ↕ read/write
┌──────────────┐ ┌──────────────┐
│ CSerDvector  │ │ CSerDvector  │  (M instâncias)
│  vect01:8080 │ │  vect02:8082 │
└──────────────┘ └──────────────┘
```

---

## Como compilar
### De forma automática (recomendada):

Recomendamos fortemente a utilização de uma IDE (IntelliJ, Eclipse) para importar o projeto Maven e compilar os módulos. 
Isto garante que as dependências entre módulos são resolvidas corretamente.
A execução do cliente 

### De forma manual:

```bash
cd isos/isysdvector

# Compilar APIM + OPE de todos os módulos (excluindo CSerDvectorCliAPIM
# que requer o servidor dvector em execução):
mvn clean install -DskipTests \
  --projects CSerDvector/CSerDvectorAPIM,\
CSerTPLM/CSerTPLMAPIM,CSerTPLM/CSerTPLMOPE,\
CSerTM/CSerTMAPIM,CSerTM/CSerTMOPE,\
CSerDvectorCli/CSerDvectorCliOPE
```

> [!NOTE]
> `CSerDvectorCliAPIM` (geração de stubs via cxf-codegen) requer o servidor DVector em execução.
> O `CSerDvectorCliOPE` já não depende desses stubs — usa JAX-WS dynamic proxy diretamente.

---

## Como executar (ordem de arranque obrigatória)

```
# 1. ZooKeeper (opcional — sem ele o TM corre em modo single-master)
#    Se tiveres Docker: docker run -p 2181:2181 zookeeper:3.9

# 2. CSerDvectorOPE (servidor vector — instância vect01)
cd isos/isysdvector
cd CSerDvector/CSerDvectorOPE
mvn quarkus:run
# → WSDL: http://localhost:8080/dvector?wsdl

# 3. CSerTPLMOPE (Two-Phase Lock Manager)
cd isos/isysdvector
cd CSerTPLM/CSerTPLMOPE
mvn quarkus:run
# → WSDL: http://localhost:8091/tplm?wsdl

# 4. CSerTMOPE (Transaction Manager)
cd isos/isysdvector
cd CSerTM/CSerTMOPE
mvn quarkus:run
# → WSDL: http://localhost:8090/tm?wsdl

# 5. CSerDvectorCliOPE (cliente — modo interactivo)
cd isos/isysdvector
cd CSerDvectorCli/CSerDvectorCliOPE
mvn quarkus:run
# Press Enter para executar 10 transacções; 'q'+Enter para sair
```

### Segunda instância de TM (tolerância a falhas)

```bash
cd isos/isysdvector
cd CSerTM/CSerTMOPE
mvn quarkus:run -Dquarkus.http.port=8092
# Esta instância fica em standby até o leader (porta 8090) cair
```

### Segundo vector (M=2)

```bash
cd CSerDvector/CSerDvectorOPE
mvn quarkus:run -Dquarkus.http.port=8082
# Cliente usa: -Ddvector.port=8082
```

---

## Protocolo de transacção (strict 2PL)

```
Cliente                    TM                    TPLM               Dvector
  │                         │                      │                    │
  ├─ beginTransaction() ──→ │                      │                    │
  │ ← txId ─────────────── │                      │                    │
  │                         │                      │                    │
  ├─ writeLock(txId, pos0) ──────────────────────→ │                    │
  │ ← true ──────────────────────────────────────- │                    │
  ├─ writeLock(txId, pos2) ──────────────────────→ │                    │
  │ ← true ──────────────────────────────────────- │                    │
  │                         │                      │                    │
  ├─ read(0) ─────────────────────────────────────────────────────────→ │
  │ ← v0 ──────────────────────────────────────────────────────────── │
  ├─ read(2) ─────────────────────────────────────────────────────────→ │
  │ ← v2 ──────────────────────────────────────────────────────────── │
  │                         │                      │                    │
  ├─ write(0, v0-x) ──────────────────────────────────────────────────→ │
  ├─ write(2, v2+x) ──────────────────────────────────────────────────→ │
  │                         │                      │                    │
  ├─ commit(txId) ────────→ │                      │                    │
  │                         ├─ unlock(txId) ──────→ │                    │
  │                         │ ← ─────────────────── │                    │
  │ ← true ─────────────── │                      │                    │
```

### Rollback (client-side)

Se qualquer operação falhar após as leituras:

1. Cliente escreve os valores antigos (`v0`, `v2`) de volta ao vector
2. Cliente chama `tm.abort(txId)` → TM chama `tplm.unlock(txId)`

---

## Benchmark

```bash
cd CSerDvectorCli/CSerDvectorCliOPE

# Benchmark com 5 threads, 50 transacções por thread
mvn quarkus:run \
  -Dbench.enabled=true \
  -Dbench.threads=5 \
  -Dbench.txPerThread=50

# Output esperado:
# [Benchmark] Threads: 5 | TX/Thread: 50
# [Benchmark] Successful: 250 | Failed: 0
# [Benchmark] Total: 250 | Elapsed: ~XXXX ms
# [Benchmark] Throughput: XX.XX TPS
# Results written to benchmark_results.csv
```

Os resultados são afegados ao ficheiro `benchmark_results.csv` (colunas: timestamp, threads, txPerThread, success, fail, total, elapsedMs, tps).

---

## Validação da invariante

O `CSerDvector` mantém internamente a verificação:

```
sum(vector[0..3]) == CONST   (onde CONST = 300 + 234 + 56 + 789 = 1379)
```

Se a soma for violada (o que não deve acontecer com o TPLM activo), o método `invariantCheck()` reporta `"Invariante VIOLADO"` e repõe o vector.

---

## Propriedades configuráveis (via `-D`)

| Propriedade                | Default          | Descrição                         |
|----------------------------|------------------|-----------------------------------|
| `dvector.port`             | `8080`           | Porta do serviço dvector          |
| `tm.port`                  | `8090`           | Porta do TM                       |
| `tplm.port`                | `8091`           | Porta do TPLM                     |
| `bench.enabled`            | `false`          | Activa modo benchmark             |
| `bench.threads`            | `5`              | Threads concorrentes no benchmark |
| `bench.txPerThread`        | `50`             | Transacções por thread            |
| `zookeeper.connect-string` | `localhost:2181` | ZooKeeper endpoint (no TM)        |
