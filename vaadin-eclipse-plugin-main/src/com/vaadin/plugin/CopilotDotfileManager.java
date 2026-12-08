package com.vaadin.plugin;

import java.io.IOException;
import java.io.Reader;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Properties;
import java.util.stream.Stream;

import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.IResource;
import org.eclipse.core.resources.IResourceChangeEvent;
import org.eclipse.core.resources.IResourceChangeListener;
import org.eclipse.core.resources.IResourceDelta;
import org.eclipse.core.resources.IResourceDeltaVisitor;
import org.eclipse.core.resources.IWorkspace;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.CoreException;
import org.eclipse.core.runtime.IPath;
import org.eclipse.core.runtime.jobs.Job;
import org.eclipse.jdt.core.IJavaProject;
import org.eclipse.jdt.core.JavaCore;

import com.vaadin.plugin.util.VaadinPluginLog;

/**
 * Manages the .copilot-plugin dotfile for Vaadin projects. Creates the dotfile in .eclipse folder when a Vaadin project
 * is opened. Removes it when the project is closed.
 */
public class CopilotDotfileManager implements IResourceChangeListener {

    private static final String DOTFILE_NAME = ".copilot-plugin";
    private static final String ECLIPSE_FOLDER = ".eclipse";
    private static final String PLUGIN_VERSION = "1.0.0"; // TODO: Get from bundle version
    private static final String LEGACY_VAADIN_FOLDER = ".vaadin";
    private static final String LEGACY_COPILOT_FOLDER = "copilot";
    private static final String LEGACY_DOTFILE_NAME = "vaadin-copilot.properties";
    private static final String VAADIN_SERVICE_CLASS = "com.vaadin.flow.server.VaadinService";
    private static final String VAADIN_GROUP_ID = "com.vaadin";
    private static final String[] BUILD_FILES = { "pom.xml", "build.gradle", "build.gradle.kts" };

    private static CopilotDotfileManager instance;

    public static CopilotDotfileManager getInstance() {
        if (instance == null) {
            instance = new CopilotDotfileManager();
        }
        return instance;
    }

    private CopilotDotfileManager() {
        // Register as resource change listener
        ResourcesPlugin.getWorkspace().addResourceChangeListener(this,
                IResourceChangeEvent.POST_CHANGE | IResourceChangeEvent.PRE_CLOSE | IResourceChangeEvent.PRE_DELETE);
    }

    /**
     * Initialize dotfiles for all open Vaadin projects and remove the legacy dotfiles that earlier plugin versions
     * wrote to every open project.
     */
    public void initialize() {
        IWorkspace workspace = ResourcesPlugin.getWorkspace();
        IProject[] projects = workspace.getRoot().getProjects();

        for (IProject project : projects) {
            if (project.isOpen()) {
                removeLegacyDotfile(project);
                if (isVaadinProject(project)) {
                    createDotfile(project);
                }
            }
        }
    }

    /**
     * Remove {@code .vaadin/copilot/vaadin-copilot.properties} if this plugin wrote it, together with its folders if
     * they are empty afterwards.
     */
    private void removeLegacyDotfile(IProject project) {
        IPath projectLocation = project.getLocation();
        if (projectLocation == null) {
            return;
        }
        Path vaadinFolder = Paths.get(projectLocation.toString(), LEGACY_VAADIN_FOLDER);
        Path copilotFolder = vaadinFolder.resolve(LEGACY_COPILOT_FOLDER);
        Path legacyDotfile = copilotFolder.resolve(LEGACY_DOTFILE_NAME);
        if (!Files.isRegularFile(legacyDotfile)) {
            return;
        }
        try {
            Properties props = new Properties();
            try (Reader reader = Files.newBufferedReader(legacyDotfile)) {
                props.load(reader);
            }
            if (!"eclipse".equals(props.getProperty("ide"))) {
                return;
            }
            Files.delete(legacyDotfile);
            deleteIfEmpty(copilotFolder);
            deleteIfEmpty(vaadinFolder);
            VaadinPluginLog.info("Removed legacy Copilot dotfile for project: " + project.getName());
            scheduleRefresh(project);
        } catch (IOException e) {
            VaadinPluginLog
                    .debug("Could not remove legacy dotfile of project " + project.getName() + ": " + e.getMessage());
        }
    }

    private static void deleteIfEmpty(Path folder) throws IOException {
        try (Stream<Path> children = Files.list(folder)) {
            if (children.findAny().isEmpty()) {
                Files.delete(folder);
            }
        }
    }

    /**
     * Cleanup dotfiles when shutting down
     */
    public void shutdown() {
        IWorkspace workspace = ResourcesPlugin.getWorkspace();
        IProject[] projects = workspace.getRoot().getProjects();

        for (IProject project : projects) {
            if (project.isOpen()) {
                removeDotfile(project);
            }
        }

        workspace.removeResourceChangeListener(this);
    }

    @Override
    public void resourceChanged(IResourceChangeEvent event) {
        if (event.getType() == IResourceChangeEvent.POST_CHANGE) {
            // Handle project open
            try {
                event.getDelta().accept(new IResourceDeltaVisitor() {
                    @Override
                    public boolean visit(IResourceDelta delta) throws CoreException {
                        IResource resource = delta.getResource();
                        if (resource instanceof IProject) {
                            IProject project = (IProject) resource;

                            // Handle newly added projects (imported or created)
                            if (delta.getKind() == IResourceDelta.ADDED) {
                                if (project.isOpen() && isVaadinProject(project)) {
                                    createDotfile(project);
                                }
                            }
                            // Handle project open/close state changes
                            else if (delta.getKind() == IResourceDelta.CHANGED
                                    && (delta.getFlags() & IResourceDelta.OPEN) != 0) {
                                if (project.isOpen() && isVaadinProject(project)) {
                                    createDotfile(project);
                                } else if (!project.isOpen()) {
                                    removeDotfile(project);
                                }
                            }
                        }
                        return true;
                    }
                });
            } catch (CoreException e) {
                VaadinPluginLog.error("Error in resource change listener", e);
            }
        } else if (event.getType() == IResourceChangeEvent.PRE_CLOSE
                || event.getType() == IResourceChangeEvent.PRE_DELETE) {
            // Handle project close/delete
            IProject project = (IProject) event.getResource();
            removeDotfile(project);
        }
    }

    /**
     * Check if a project is a Vaadin project, i.e. it declares a com.vaadin dependency in its build file, has
     * flow-server on its classpath or contains Vaadin routes. The build file is checked first because the classpath of
     * a project might not be resolved yet, e.g. during workbench startup or right after import.
     */
    private boolean isVaadinProject(IProject project) {
        if (!project.isOpen()) {
            return false;
        }

        for (String buildFileName : BUILD_FILES) {
            IResource buildFile = project.findMember(buildFileName);
            if (buildFile != null && buildFile.exists()) {
                try {
                    String content = Files.readString(Paths.get(buildFile.getLocationURI()));
                    if (content.contains(VAADIN_GROUP_ID)) {
                        return true;
                    }
                } catch (Exception e) {
                    VaadinPluginLog.debug("Could not read " + buildFileName + " of project " + project.getName() + ": "
                            + e.getMessage());
                }
            }
        }

        try {
            if (!project.hasNature(JavaCore.NATURE_ID)) {
                return false;
            }
            IJavaProject javaProject = JavaCore.create(project);
            if (javaProject.findType(VAADIN_SERVICE_CLASS) != null) {
                return true;
            }
            return !new VaadinProjectAnalyzer(javaProject).findVaadinRoutes().isEmpty();
        } catch (Exception e) {
            VaadinPluginLog
                    .debug("Could not check the classpath of project " + project.getName() + ": " + e.getMessage());
            return false;
        }
    }

    /**
     * Create the .copilot-plugin dotfile for a project
     */
    private void createDotfile(IProject project) {
        try {
            IPath projectLocation = project.getLocation();
            if (projectLocation == null) {
                return;
            }

            // Create .eclipse folder if it doesn't exist
            Path eclipseFolder = Paths.get(projectLocation.toString(), ECLIPSE_FOLDER);
            Files.createDirectories(eclipseFolder);

            // Create the dotfile
            Path dotfilePath = eclipseFolder.resolve(DOTFILE_NAME);

            // Get the REST service endpoint
            String endpoint = getEndpoint();

            // Get supported actions from CopilotRestService
            String[] supportedActions = { "write", "writeBase64", "delete", "refresh", "showInIde", "undo", "redo",
                    "getVaadinRoutes", "getVaadinComponents", "getVaadinEntities", "getVaadinSecurity",
                    "getVaadinVersion", "getModulePaths", "compileFiles", "restartApplication", "reloadMavenModule",
                    "heartbeat" };

            // Create properties content
            Properties props = new Properties();
            props.setProperty("endpoint", endpoint);
            props.setProperty("ide", "eclipse");
            props.setProperty("version", PLUGIN_VERSION);
            props.setProperty("supportedActions", String.join(",", supportedActions));

            // Write properties to string
            StringWriter stringWriter = new StringWriter();
            props.store(stringWriter, "Vaadin Copilot Integration Runtime Properties");

            // Write to file
            Files.writeString(dotfilePath, stringWriter.toString());

            scheduleRefresh(project);

            VaadinPluginLog.info("Created .copilot-plugin dotfile for project: " + project.getName());

        } catch (Exception e) {
            VaadinPluginLog.error("Failed to create dotfile for project " + project.getName() + ": " + e.getMessage(),
                    e);
        }
    }

    private static void scheduleRefresh(IProject project) {
        // Schedule refresh as a workspace job to avoid resource tree lock issues
        Job refreshJob = Job.create("Refresh project " + project.getName(), monitor -> {
            try {
                if (project.exists() && project.isOpen()) {
                    project.refreshLocal(IResource.DEPTH_INFINITE, monitor);
                }
            } catch (CoreException e) {
                // Log but don't fail - refresh is not critical
                VaadinPluginLog.error("Failed to refresh project " + project.getName() + ": " + e.getMessage());
            }
        });
        refreshJob.setRule(project);
        refreshJob.schedule(100); // Small delay to ensure resource tree is unlocked
    }

    private static String getEndpoint() {
        return System.getProperty("vaadin.copilot.endpoint", "http://localhost:0/copilot");
    }

    /**
     * Remove the .copilot-plugin dotfile for a project
     */
    private void removeDotfile(IProject project) {
        try {
            IPath projectLocation = project.getLocation();
            if (projectLocation == null) {
                return;
            }

            Path dotfilePath = Paths.get(projectLocation.toString(), ECLIPSE_FOLDER, DOTFILE_NAME);
            if (Files.exists(dotfilePath)) {
                Files.delete(dotfilePath);
                VaadinPluginLog.info("Removed .copilot-plugin dotfile for project: " + project.getName());
            }

        } catch (Exception e) {
            VaadinPluginLog.error("Failed to remove dotfile for project " + project.getName() + ": " + e.getMessage());
        }
    }

    /**
     * Update the dotfile for a project (e.g., when endpoint changes)
     */
    public void updateDotfile(IProject project) {
        if (project.isOpen() && isVaadinProject(project)) {
            createDotfile(project);
        }
    }

    /**
     * Create the dotfile for a project that is known to use Vaadin, e.g. because its resolved classpath contains
     * Vaadin, unless an up-to-date dotfile already exists.
     */
    public void ensureDotfile(IProject project) {
        IPath projectLocation = project.getLocation();
        if (projectLocation == null) {
            return;
        }
        Path dotfilePath = Paths.get(projectLocation.toString(), ECLIPSE_FOLDER, DOTFILE_NAME);
        if (Files.exists(dotfilePath)) {
            Properties props = new Properties();
            try (Reader reader = Files.newBufferedReader(dotfilePath)) {
                props.load(reader);
                if (getEndpoint().equals(props.getProperty("endpoint"))) {
                    return;
                }
            } catch (IOException e) {
                VaadinPluginLog.debug("Could not read dotfile of project " + project.getName() + ": " + e.getMessage());
            }
        }
        createDotfile(project);
    }
}
