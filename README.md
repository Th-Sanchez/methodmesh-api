# methodmesh-api

Backend local de análise estática Java para o **MethodMesh** (Java Spatial Code Explorer), construído com **Java 21**, **Spring Boot 3.4** e **JavaParser + JavaSymbolSolver**.

## Recursos

- Descoberta automática de todos os `src/main/java` (projetos simples e multi-módulo Maven/Gradle, ignorando `target/`, `build/`, `.git/`, `node_modules/`).
- Indexação em duas passadas com `JavaParser` (Java 21) e `CombinedTypeSolver`.
- Detecção de pontos de entrada (`@RestController`/`@Controller` com rotas HTTP combinadas e `main(String[])`).
- Resolução polimórfica de interfaces e classes abstratas (`DIRECT`, `INTERFACE_SINGLE_IMPL`, `INTERFACE_MULTI_IMPL`, `INTERFACE_NO_IMPL` para Spring Data/Feign).
- Fallback resiliente para código com **Lombok** (`@Data`, `@Getter`, `@RequiredArgsConstructor`), getters encadeados, `MethodReferenceExpr` e dependências externas ausentes no classpath.
- Índice reverso de `incomingCallers` por método.

## Pré-requisitos

- Java 21+
- Maven 3.9+

## Executando localmente

```bash
mvn spring-boot:run
```

A API sobe por padrão em `http://localhost:8080` com CORS habilitado para `http://localhost:5173`.

## Endpoints REST

| Método | Rota | Descrição |
| :--- | :--- | :--- |
| `GET` | `/api/health` | Status da API |
| `POST` | `/api/project/load` | Carrega e indexa um projeto Java (`{ "projectPath": "..." }`) |
| `GET` | `/api/project/status` | Retorna status e estatísticas do projeto carregado |
| `POST` | `/api/project/reload` | Reindexa o projeto atual do disco |
| `GET` | `/api/project/methods?q=&onlyEntryPoints=&limit=` | Busca filtrada de métodos e pontos de entrada |
| `GET` | `/api/methods?id=<methodSignatureId>` | Retorna código-fonte, `outgoingCalls` (linha/coluna exata) e `incomingCallers` |

## Testes

```bash
mvn test
```
