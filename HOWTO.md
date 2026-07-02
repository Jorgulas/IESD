# HOWTO — Cluster kind + Podman + serviços ISoS

Guia passo-a-passo para subir os serviços (`cser-dvector`, `cser-tm`, `cser-tplm`, `zookeeper`) num cluster
Kubernetes local com `kind`, usando **Podman** como container runtime (sem depender do Docker Desktop).

## Pré-requisitos

- Podman Desktop instalado, com a máquina a correr:
  ```powershell
  podman machine start
  podman info   # deve responder sem erro
  ```
- `kind.exe` e `kubectl.exe` (já incluídos na raiz do repositório)
- JDK 17 + Maven

---

## 1. Compilar os módulos Quarkus

```powershell
cd isysdvector
mvn clean package -DskipTests --projects CSerDvector/CSerDvectorOPE,CSerTM/CSerTMOPE,CSerTPLM/CSerTPLMOPE -am
```

Isto gera `target/quarkus-app/` em cada módulo, que os `Dockerfile` respetivos usam como base da imagem.

## 2. Construir as imagens OCI com Podman

```powershell
podman build -t isos/cser-dvector:latest CSerDvector/CSerDvectorOPE
podman build -t isos/cser-tm:latest CSerTM/CSerTMOPE
podman build -t isos/cser-tplm:latest CSerTPLM/CSerTPLMOPE
cd ..
```

> O Podman prefixa imagens locais sem registry explícito com `localhost/` (ex.: `localhost/isos/cser-dvector:latest`).
> Os manifests em `k8s/` já referenciam o nome completo `localhost/isos/...` por causa disto (ver secção de problemas encontrados).

## 3. Criar o cluster kind com o provider Podman

`kind` usa Docker por omissão; para forçar o Podman:

```powershell
$env:KIND_EXPERIMENTAL_PROVIDER = "podman"
./kind.exe create cluster --config kind-cluster.yaml
```

`kind-cluster.yaml` mapeia as portas do host `30080/30090/30091` para o node do cluster, para aceder aos
`NodePort` diretamente em `localhost`.

> **Importante (PowerShell):** `$env:KIND_EXPERIMENTAL_PROVIDER` só vive na sessão atual do terminal. Tem de
> ser definida em **todas** as shells novas onde se corra `kind` (`create cluster`, `load`, `get clusters`,
> `delete cluster`, …). Para persistir entre sessões:
> ```powershell
> [System.Environment]::SetEnvironmentVariable("KIND_EXPERIMENTAL_PROVIDER", "podman", "User")
> ```
> (é preciso reabrir o terminal)

## 4. Carregar as imagens no cluster

`kind load docker-image` tem um [bug conhecido](https://github.com/kubernetes-sigs/kind/issues/3105) com o
provider Podman — chama sempre o binário `docker` internamente, o que falha se o Docker não estiver a correr.
O workaround é exportar as imagens para `.tar` e usar `kind load image-archive`:

```powershell
podman save -o cser-dvector.tar isos/cser-dvector:latest
podman save -o cser-tm.tar       isos/cser-tm:latest
podman save -o cser-tplm.tar     isos/cser-tplm:latest

./kind.exe load image-archive cser-dvector.tar
./kind.exe load image-archive cser-tm.tar
./kind.exe load image-archive cser-tplm.tar

Remove-Item *.tar
```

## 5. Aplicar os manifests Kubernetes

```powershell
./kubectl.exe apply -f k8s/
./kubectl.exe get pods,svc
```

Esperado — todos os pods `1/1 Running`:

```
NAME                                READY   STATUS    RESTARTS   AGE
pod/cser-dvector-...                1/1     Running   0          ...
pod/cser-tm-...                     1/1     Running   0          ...
pod/cser-tplm-...                   1/1     Running   0          ...
pod/zookeeper-...                   1/1     Running   0          ...
```

## 6. Aceder aos serviços

Graças ao mapeamento de portas do `kind-cluster.yaml`, os `NodePort` ficam acessíveis diretamente em `localhost`:

| Serviço      | WSDL                                    |
|--------------|------------------------------------------|
| `cser-dvector` | http://localhost:30080/dvector?wsdl   |
| `cser-tm`      | http://localhost:30090/tm?wsdl        |
| `cser-tplm`    | http://localhost:30091/tplm?wsdl      |

O ZooKeeper não tem `NodePort` (é `ClusterIP`, resolvido internamente pelo TM via DNS `zookeeper:2181`). Para
o inspecionar a partir do host, se necessário:

```powershell
./kubectl.exe port-forward svc/zookeeper 2181:2181
```

---

## Problemas existentes

1. **`KIND_EXPERIMENTAL_PROVIDER` não persiste entre shells** — `export` (sintaxe bash) não funciona em
   PowerShell; é preciso `$env:KIND_EXPERIMENTAL_PROVIDER = "podman"` em cada sessão nova.
2. **`kind load docker-image` falha com Podman** (`ERROR: image ... not present locally`) mesmo com a imagem
   presente — bug do `kind` que chama sempre `docker` para verificar a imagem. Contornado com
   `podman save` + `kind load image-archive`.
3. **`ErrImageNeverPull`** — as imagens locais do Podman ficam guardadas como `localhost/isos/...:latest`
   (prefixo automático do Podman), mas os manifests referenciavam `isos/...:latest`, que o Kubernetes
   normaliza para `docker.io/isos/...:latest`. Com `imagePullPolicy: Never` os nomes têm de coincidir
   exatamente com o que está no containerd do node (verificável com `crictl images` dentro do node). Corrigido
   apontando os manifests para `localhost/isos/...:latest`.
4. **Lock órfão no TPLM bloqueia tudo, mesmo com 1 thread** — o `LockManagerImpl` guarda os locks só em
   memória e sem timeout: um lock só é libertado quando `tm.commit()`/`tm.abort()` chama `unlock(txId)`
   explicitamente. Se o processo cliente for interrompido a meio de uma transação (ex.: `Ctrl+C` a meio do
   benchmark, crash, terminal fechado), essa transação nunca chama `unlock()` e o lock fica preso **para
   sempre** — todas as transações seguintes ficam em contention permanente logo na primeira tentativa,
   mesmo sem mais nenhum cliente concorrente. Sintoma nos logs do TPLM (`kubectl logs deployment/cser-tplm`):
   `writeLock DENIED` repetido sempre pelo mesmo `txId` antigo. Não há como libertar o lock via API (não
   existe operação de "force unlock"); a solução é reiniciar os pods para limpar o estado em memória:
   ```powershell
   ./kubectl.exe rollout restart deployment/cser-tplm deployment/cser-tm
   ./kubectl.exe rollout status deployment/cser-tplm --timeout=60s
   ./kubectl.exe rollout status deployment/cser-tm --timeout=60s
   ```
   **Prevenção:** deixar sempre o benchmark correr até ao fim (não interromper a meio); se precisar de
   parar, prefira esperar pelo fim do batch de transações em curso.

---

## Teste de carga (stress test)

O `CSerDvectorCliOPE` já inclui um modo de benchmark (`BenchmarkRunner`, ver [README.md](README.md#benchmark))
que dispara N threads a correr transações completas (`begin → lock → read/write → commit`) via 2PL real
contra o TM/TPLM/DVector. Como o endpoint é sempre `http://localhost:<porta>`, basta apontar as portas para os
`NodePort` do cluster em vez das portas locais dos processos `mvn quarkus:run`:

```powershell
cd isysdvector/CSerDvectorCli/CSerDvectorCliOPE

mvn quarkus:run -Dbench.enabled=true -Dbench.threads=20 -Dbench.txPerThread=200 -Ddvector.port=30080  -Dtm.port=30090 -Dtplm.port=30091
```

O fluxo do pedido é: `localhost:30080` (host) → node do kind (`extraPortMappings`) → `kube-proxy` → Service
`cser-dvector` (`NodePort`) → Pod. Os resultados (throughput, sucessos/falhas) são escritos em
`benchmark_results.csv`, permitindo comparar TPS entre execução local (trabalho.01) e execução em Kubernetes.

### Para aumentar a carga

- **Mais threads / mais transações por thread** — subir `bench.threads` e `bench.txPerThread` gradualmente
  até começar a ver falhas ou degradação de TPS (é isso que revela o limite do TM/TPLM single-master).
- **Múltiplos processos cliente em paralelo** — em vez de só threads dentro da mesma JVM, correr várias
  instâncias do `BenchmarkRunner` em simultâneo (várias janelas PowerShell, ou um loop `Start-Job`), para
  validar que o TPLM serializa corretamente pedidos vindos de clientes independentes, não só de threads
  irmãs.
- **Monitorizar recursos durante o teste**:
  ```powershell
  ./kubectl.exe top pods
  podman stats
  ```

### O que não fazer

`cser-dvector`, `cser-tm` e `cser-tplm` estão desenhados como singleton (estado em memória / eleição de
líder via ZooKeeper). **Não usar `kubectl scale --replicas=N>1`** nestes deployments para gerar mais carga —
isso quebraria a invariante do vetor (múltiplas réplicas com estado independente) em vez de testar
concorrência real. O eixo de carga correto é o número de threads/clientes, não o número de réplicas do
servidor.

---

## Ter mais capacidade a atender pedidos (escala vertical)

Como `cser-dvector` e `cser-tplm` não podem ter réplicas (ver secção anterior), a forma correta de atender
mais pedidos é dar mais capacidade ao pod único, em vez de o multiplicar. Passos:

### 1. Mais recursos para a máquina Podman

Por omissão a `podman-machine-default` tem só 2 GiB de RAM, partilhados por todo o cluster (control-plane +
3 JVMs + ZooKeeper). É o teto real do sistema.

> **Nota:** com o provider **WSL** (o usado por omissão no Windows), `podman machine set --memory` e
> `--cpus` **não são suportados** (`Error: changing memory/CPUs not supported for WSL machines`) — esse
> comando só funciona nos providers Hyper-V/QEMU, onde a máquina corre numa VM dedicada. No WSL2 os recursos
> são geridos globalmente, não por-máquina, por isso o ajuste faz-se em `.wslconfig`:

```powershell
notepad "$env:USERPROFILE\.wslconfig"
```

Conteúdo (criar o ficheiro se não existir):

```ini
[wsl2]
memory=4GB
processors=4
```

> **Aviso:** `wsl --shutdown` desliga **todas** as distribuições WSL2 em execução, não só a do Podman — feche
> ou grave trabalho noutras sessões WSL antes de continuar.

```powershell
wsl --shutdown
podman machine start podman-machine-default
podman machine inspect podman-machine-default   # confirmar Memory atualizada
```

### 2. `resources` nos manifests

Nenhum `Deployment` em `k8s/` define `requests`/`limits`, por isso o Kubernetes não reserva nada e os pods
competem entre si sem previsibilidade. Adicionar ao `spec.template.spec.containers[]` de
`cser-dvector.yaml`, `cser-tm.yaml` e `cser-tplm.yaml`:

```yaml
resources:
  requests: { cpu: "250m", memory: "256Mi" }
  limits:   { cpu: "1000m", memory: "512Mi" }
```

### 3. Heap da JVM alinhado com o limite

Os `Dockerfile` já definem `JAVA_OPTS` mas sem `-Xmx`; sem isso a JVM pode dimensionar mal o heap face ao
`limits.memory` do passo anterior. Adicionar ao `JAVA_OPTS` de cada `Dockerfile`:

```
-XX:MaxRAMPercentage=75.0
```

### 4. Mais threads HTTP no Quarkus

Cada serviço aceita pedidos com o pool de workers por omissão (~200 threads, mas limitado por
`io-threads` = 2×vCPUs vistos pelo container). Para aproveitar os recursos extra, em cada
`application.properties` (dos módulos `CSerDvectorOPE`, `CSerTMOPE`, `CSerTPLMOPE`):

```properties
quarkus.http.io-threads=8
quarkus.thread-pool.max-threads=200
```

> **Nota:** como o `LockManagerImpl` usa `synchronized`, mais threads ajudam a receber/processar pedidos em
> paralelo até ao ponto do lock, mas o TPLM continua a serializar o acesso — é aí que fica o teto real de
> throughput, não nas threads HTTP.

### 5. Aplicar e validar

Depois de alterar os `Dockerfile`/`application.properties`/manifests, repetir o build+load+apply (secções 1
a 5 deste guia) e voltar a correr o benchmark para comparar o TPS antes/depois.
