package com.autoqa.repository.service;

import com.autoqa.feature.entity.Feature;
import com.autoqa.feature.entity.FeatureSpecification;
import com.autoqa.feature.repository.FeatureRepository;
import com.autoqa.feature.repository.FeatureSpecificationRepository;
import com.autoqa.feature.service.FeatureParserService;
import com.autoqa.project.entity.Project;
import com.autoqa.project.repository.ProjectRepository;
import com.autoqa.testplan.entity.TestScenario;
import com.autoqa.testplan.repository.TestScenarioRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.mockito.AdditionalAnswers.returnsFirstArg;

class SourceScenarioDetectorTest {
    @TempDir Path root;

    @Test
    void usesTheMountedPublicGetRouteAndDoesNotInventInputsOrProbeFixtures() throws IOException {
        write("app.js", """
                const books = require("./routes/books");
                app.use("/api/v1", books);
                app.get("/ping", (req, res) => res.send("pong"));
                """);
        write("routes/books.js", """
                router.get("/books", async (req, res) => res.json([]));
                router.get("/books/:id", getBook);
                router.get("/orders", authenticate, listOrders);
                router.post("/new", addBook);
                /*
                router.get("/removed", oldHandler);
                */
                """);
        write("routes/unmounted.js", "router.get('/orphan', list);");
        write("tests/mock.js", "app.get('/fake', mock);");

        String spec = new SourceScenarioDetector().generate(root, "Bookshop");
        assertThat(spec).contains("- Send GET /api/v1/books\n- Expected: HTTP 2xx\n- Expected: JSON response", "- Send GET /ping\n- Expected: HTTP 2xx\n\n",
                        "- Source: " + Path.of("routes", "books.js"))
                .doesNotContain("- Send GET /books", ":id", "/orders", "/new", "/removed", "/orphan", "/fake", "/health", "status < 500");
    }

    @Test
    void checksTheDeclaredCaseSensitivePathAndAMarkerFromItsOwnView() throws IOException {
        write("src/App.jsx", """
                import Catalog from './Catalog';
                import Item from './Item';
                const app = <Routes>
                  {/* Routes available without fixtures */}
                  <Route index element={<Item />} />
                  <Route path="/Books/:id" element={<Item />} />
                  <Route path="/BrowseBooks" element={<Catalog />} />
                  {admin && <Route path="/staff" element={<Catalog />} />}
                </Routes>;
                """);
        write("src/Catalog.jsx", "export default function Catalog() { return (<main><h1>New arrivals</h1></main>); }");
        write("src/Item.jsx", "export default function Item() { return (<main><h1>Item details</h1></main>); }");
        String spec = new SourceScenarioDetector().generate(root, "Bookshop");
        assertThat(spec).contains("- Open /BrowseBooks\n- Expected: page path: /BrowseBooks\n- Expected: visible heading: New arrivals",
                        "- Source: " + Path.of("src", "Catalog.jsx"))
                .doesNotContain(":id", "Item details", "/staff", "Expected: BrowseBooks");
    }

    @Test
    void leavesPlanEmptyWhenThereIsNoGroundedCheck() throws IOException {
        write("package.json", "{\"name\":\"some-service\"}");
        write("index.html", "<div id='root'></div>");
        assertThat(new SourceScenarioDetector().generate(root, "Some service")).isEmpty();
    }

    @Test
    void provenanceIsNotExecutedAsAManualStepAndTheWorkerReceivesTheHttpCheck() throws IOException {
        write("app.js", "app.get('/catalog', (req, res) => res.json([]));");
        var specs = mock(FeatureSpecificationRepository.class);
        var features = mock(FeatureRepository.class);
        var scenarios = mock(TestScenarioRepository.class);
        var projects = mock(ProjectRepository.class);
        var projectId = UUID.randomUUID();
        var userId = UUID.randomUUID();
        when(projects.findByIdAndUserId(projectId, userId)).thenReturn(Optional.of(new Project()));
        when(specs.save(any(FeatureSpecification.class))).thenAnswer(returnsFirstArg());
        when(features.save(any(Feature.class))).thenAnswer(returnsFirstArg());
        new FeatureParserService(specs, features, scenarios, projects).parseAndStore(projectId, userId,
                new SourceScenarioDetector().generate(root, "Catalog"), "auto-detected-features.md", true);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Iterable<TestScenario>> saved = ArgumentCaptor.forClass(Iterable.class);
        verify(scenarios).saveAll(saved.capture());
        TestScenario scenario = saved.getValue().iterator().next();
        var json = new ObjectMapper();
        assertThat(scenario.getSource()).isEqualTo("AUTO_DETECTED");
        assertThat(scenario.getDescription()).contains("app.js");
        assertThat(json.readTree(scenario.getActions())).isEqualTo(json.readTree("""
                [{"type":"API_REQUEST","value":"GET","target":"/catalog"}]"""));
        assertThat(json.readTree(scenario.getExpectedOutcomes()).get(0).get("description").asText()).isEqualTo("HTTP 2xx");
    }

    @Test
    void detectsNextJsAppRouterPagesAndFastApiEndpointsSkippingAuthAndDynamicOnes() throws IOException {
        write("frontend/next.config.ts", "export default {};");
        write("frontend/package.json", "{\"name\":\"web\",\"dependencies\":{\"next\":\"15.0.0\"}}");
        write("frontend/src/app/(auth)/login/page.tsx", """
                export default function LoginPage() {
                  return (
                    <div className={styles.wrap}>
                      {/* Header banner */}
                      <h2>
                        Welcome back
                      </h2>
                      <form onSubmit={handleSubmit}>{error && <span>{error}</span>}</form>
                    </div>
                  );
                }
                """);
        write("frontend/src/app/practice/page.tsx", """
                export default function PracticePage() {
                  if (loading) {
                    return (<div className="spinner" />);
                  }
                  return (
                    <main>
                      <h1>Practice Arena</h1>
                      {items.map(i => <div key={i.id}>{i.title}</div>)}
                    </main>
                  );
                }
                """);
        write("frontend/src/app/page.tsx", """
                export default function Home() {
                  if (!isLoading && !user) {
                    router.push('/login');
                  }
                  return (<main><h1>Protected Home</h1></main>);
                }
                """);
        write("frontend/src/app/editor/[matchId]/page.tsx", "export default function Editor() { return (<h1>Editor</h1>); }");

        write("backend/app/core/config.py", "class Settings:\n    API_V1_STR: str = \"/api/v1\"\nsettings = Settings()\n");
        write("backend/app/main.py", """
                from fastapi import FastAPI
                from app.core.config import settings
                from app.api import auth, questions
                app = FastAPI()
                app.include_router(auth.router, prefix=f"{settings.API_V1_STR}/auth", tags=["auth"])
                app.include_router(questions.router, prefix=f"{settings.API_V1_STR}/questions", tags=["questions"])

                @app.get("/")
                async def root():
                    return {"message": "Welcome to MeetCode API"}
                """);
        write("backend/app/api/questions.py", """
                from fastapi import APIRouter, Depends
                router = APIRouter()

                @router.get("/")
                async def read_questions(current_user = Depends(deps.get_current_user_optional)):
                    return []

                @router.get("/{slug}")
                async def read_question(slug: str):
                    return {}
                """);
        write("backend/app/api/auth.py", """
                from fastapi import APIRouter, Depends
                router = APIRouter()

                @router.get("/me")
                async def read_me(current_user = Depends(deps.get_current_user)):
                    return {}
                """);

        String spec = new SourceScenarioDetector().generate(root, "Meetcode");
        assertThat(spec)
                .contains("- Send GET /\n- Expected: HTTP 2xx\n- Expected: JSON response")
                .contains("- Send GET /api/v1/questions/\n- Expected: HTTP 2xx\n- Expected: JSON response")
                .contains("- Open /login\n- Expected: page path: /login\n- Expected: visible heading: Welcome back")
                .contains("- Open /practice\n- Expected: page path: /practice\n- Expected: visible heading: Practice Arena")
                .doesNotContain("/api/v1/auth/me", "{slug}", "Protected Home", "[matchId]", "Editor");
    }

    @Test
    void detectsNextJsAppRouterViewsAndSpringGetEndpointsConservatively() throws IOException {
        write("frontend/package.json", "{\"dependencies\":{\"next\":\"16.0.0\"}}");
        write("frontend/src/app/page.tsx", """
                export default function Home() {
                  return (<div><h1><Lock className="w-5 h-5" />Security Overview</h1></div>);
                }
                """);
        write("frontend/src/app/findings/page.tsx", """
                const Badge = () => <span>Open</span>;
                export default function Findings() {
                  return (
                    <div>
                      {toast && <div>Saved</div>}
                      <h1>Ecosystem & Integrations</h1>
                    </div>
                  );
                }
                """);
        write("frontend/src/app/findings/[id]/page.tsx", """
                export default function FindingDetail() { return (<main><h1>Finding Detail</h1></main>); }
                """);
        write("backend/src/main/java/com/app/ProjectController.java", """
                @RestController
                @RequestMapping("/api/v1/projects")
                public class ProjectController {
                    @GetMapping
                    public ResponseEntity<List<String>> list(Pageable pageable) { return null; }
                    @GetMapping("/{id}")
                    public String get(@PathVariable String id) { return id; }
                    @GetMapping("/search")
                    public List<String> search(@RequestParam String q) { return List.of(); }
                }
                """);
        write("demo-vulnerable-app/src/main/java/com/vuln/AdminController.java", """
                @RestController
                @RequestMapping("/api/admin")
                public class AdminController {
                    @GetMapping("/config")
                    public Map<String, String> config() { return Map.of(); }
                }
                """);

        String spec = new SourceScenarioDetector().generate(root, "App");
        assertThat(spec).contains(
                        "- Send GET /api/v1/projects\n- Expected: HTTP 2xx\n- Expected: JSON response",
                        "- Open /\n- Expected: page path: /\n- Expected: visible heading: Security Overview",
                        "- Open /findings\n- Expected: page path: /findings\n- Expected: visible heading: Ecosystem & Integrations")
                .doesNotContain("[id]", "Finding Detail", "/search", "/api/admin/config", "/{id}");
    }

    private void write(String file, String source) throws IOException {
        Path path = root.resolve(file);
        Files.createDirectories(path.getParent());
        Files.writeString(path, source);
    }
}
