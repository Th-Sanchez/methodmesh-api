# methodmesh-api

Backend local de análise estática Java para o **MethodMesh** (Java Spatial Code Explorer), construído com **Java 21**, **Spring Boot 3.4** e **JavaParser + JavaSymbolSolver**.

## Recursos

- Descoberta automática de todos os `src/main/java` e `src/main/kotlin` (e opcionalmente `src/test/java` / `src/test/kotlin`, suportando projetos simples e multi-módulo Maven/Gradle, ignorando `target/`, `build/`, `.git/`, `node_modules/`).
- Indexação híbrida **Java + Kotlin** com `JavaParser` (Java 21), `CombinedTypeSolver` e `KotlinFileParser` com interoperabilidade Java ↔ Kotlin.
- Detecção de pontos de entrada categorizados (`HTTP`, `MAIN`, `EVENT`, `SCHEDULED`, `KAFKA`, `RABBIT`).
- Resolução polimórfica de interfaces/classes abstratas (`DIRECT`, `INTERFACE_SINGLE_IMPL`, `INTERFACE_MULTI_IMPL`, `INTERFACE_NO_IMPL`) e eventos Spring (`publishEvent` → `@EventListener` / `@TransactionalEventListener` / `@ApplicationModuleListener`).
- Fallback resiliente para **Lombok** (`@Data`, `@Getter`, `@RequiredArgsConstructor`), getters encadeados, `MethodReferenceExpr` e dependências externas ausentes.
- Extração de badges de efeitos colaterais (`@Transactional`, `@Async`, `@Cache*`, `@PreAuthorize`, `@Retryable`, `@Query`, `@Modifying`, `@FeignClient`, `@HttpExchange`, `HTTP:RestClient`/`WebClient`/`RestTemplate`, `@Test`), campos da classe, tipos referenciados e inspeção de tipos (`GET /api/types`).
- Auto-expansão em BFS (`GET /api/methods/expand`), Path Finder A→B (`GET /api/methods/paths`), resolução de stacktraces Java (`POST /api/project/stacktrace`) e Git Diff espacial (`GET /api/project/git/diff`).
- File Watcher com `WatchService` + **reindexação incremental real** + SSE (`GET /api/project/events`) para live reload automático ao salvar `.java`.
- Suporte opcional a `src/test/java` (`includeTests`) e fluxos versionados no repositório (`.methodmesh/flows/`).
- Modo executável único (`methodmesh-standalone.jar`) servindo o frontend embutido e carregando automaticamente o projeto via CLI (`methodmesh .`).

## Pré-requisitos

- Java 21+
- Maven 3.9+

## Executando localmente (modo dev)

```bash
mvn spring-boot:run
```

A API sobe por padrão em `http://localhost:8080` com CORS habilitado para `http://localhost:5173`.

## Empacotamento Standalone (`methodmesh .`)

Gera um único JAR executável contendo backend + frontend embutido:

```powershell
# Windows (PowerShell)
.\scripts\build-standalone.ps1

# Rodar a partir de qualquer projeto Java
.\scripts\methodmesh.cmd .
.\scripts\methodmesh.cmd C:\caminho\do\projeto --port 9090
```

```bash
# macOS / Linux
./scripts/build-standalone.sh
./scripts/methodmesh .
```

*(Dica: adicione `methodmesh-api/scripts` ao `PATH` para rodar `methodmesh .` diretamente de qualquer repositório Java.)*

## Endpoints REST

| Método | Rota | Descrição |
| :--- | :--- | :--- |
| `GET` | `/api/health` | Status da API |
| `POST` | `/api/project/load` | Carrega e indexa um projeto Java (`{ "projectPath": "...", "includeTests": false }`) |
| `GET` | `/api/project/status` | Retorna status e estatísticas do projeto carregado |
| `POST` | `/api/project/reload?includeTests=` | Reindexa o projeto atual do disco (opcionalmente alternando `src/test/java`) |
| `GET` | `/api/project/events` | Stream SSE de live reload incremental quando arquivos `.java` mudam |
| `GET` | `/api/project/flows` | Lista fluxos versionados em `.methodmesh/flows/` do projeto |
| `GET` | `/api/project/flows/{id}` | Lê o conteúdo JSON de um fluxo versionado |
| `POST` | `/api/project/flows` | Salva um fluxo `.methodmesh.json` em `.methodmesh/flows/` |
| `DELETE` | `/api/project/flows/{id}` | Remove um fluxo de `.methodmesh/flows/` |
| `GET` | `/api/project/methods?q=&onlyEntryPoints=&limit=` | Busca filtrada de métodos e pontos de entrada |
| `POST` | `/api/project/stacktrace` | Mapeia uma stacktrace Java em cadeia de execução no projeto |
| `GET` | `/api/project/git/refs` | Lista branch atual e refs sugeridas para comparação Git |
| `GET` | `/api/project/git/diff?base=HEAD` | Mapeia métodos adicionados/modificados em relação à ref Git |
| `GET` | `/api/methods?id=<methodSignatureId>` | Código-fonte, chamadas, `incomingCallers`, campos e tipos referenciados |
| `GET` | `/api/methods/expand?id=&maxDepth=&maxNodes=` | Expande subgrafo de chamadas em BFS |
| `GET` | `/api/methods/paths?from=&to=&maxDepth=&maxPaths=` | Encontra caminhos mais curtos entre dois métodos |
| `POST` | `/api/methods/dataflow` | Rastreia fluxo de dados de um símbolo/parâmetro entre os nós abertos |
| `POST` | `/api/ai/analyze` | Síntese arquitetural local ou via provedor LLM (OpenAI/Ollama) para fluxo, PR diff ou stacktrace |
| `GET` | `/api/types?fqn=<typeFqn>` | Definição completa, campos e métodos de um tipo do projeto |

## Testes

```bash
mvn test
```
