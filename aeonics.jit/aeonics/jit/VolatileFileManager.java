package aeonics.jit;

import java.io.IOException;
import java.lang.module.ModuleReader;
import java.lang.module.ModuleReference;
import java.lang.module.ResolvedModule;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

import javax.tools.FileObject;
import javax.tools.ForwardingJavaFileManager;
import javax.tools.JavaFileManager;
import javax.tools.JavaFileObject;
import javax.tools.StandardLocation;
import javax.tools.JavaFileObject.Kind;

import aeonics.Plugin;
import aeonics.manager.Logger;
import aeonics.manager.Manager;

class VolatileFileManager extends ForwardingJavaFileManager<JavaFileManager>
{
	private String currentModuleName;
	private DynamicClassLoader currentClassLoader;

	// module name -> the .class entries of its jar. The plugin layer is defined once at boot, so
	// the entries never change: a jar changed on disk afterwards is not loaded at runtime either
	private static final Map<String, List<String>> pluginClasses = new ConcurrentHashMap<>();

	public VolatileFileManager(String moduleName, JavaFileManager parent)
	{
		super(parent);
		currentModuleName = moduleName;
		currentClassLoader = new DynamicClassLoader(moduleName);
	}

	/**
	 * Finds the module as it was resolved in the plugin layer, or in one of its parent layers.
	 * @param name the module name
	 * @return the module reference, or empty if no such module is loaded
	 */
	private static Optional<ModuleReference> pluginReference(String name)
	{
		return Plugin.getModuleLayer().configuration().findModule(name).map(ResolvedModule::reference);
	}

	private static List<String> pluginClasses(ModuleReference reference)
	{
		// a failed read is not cached so that the next compilation retries it
		return pluginClasses.computeIfAbsent(reference.descriptor().name(), name ->
		{
			try( ModuleReader reader = reference.open() )
			{
				return reader.list().filter(entry -> entry.endsWith(".class")).collect(Collectors.toUnmodifiableList());
			}
			catch(Exception e)
			{
				Manager.of(Logger.class).warning(Compiler.class, e);
				return null;
			}
		});
	}
	
	@Override
	public Location getLocationForModule(Location location, String moduleName) throws IOException
	{
		Location l = super.getLocationForModule(location, moduleName);
		if( l != null ) return l;
		
		return new DynamicLocation.Plugin(moduleName);
	}
	
	@Override
	public Location getLocationForModule(Location location, JavaFileObject fo) throws IOException
	{
		if( location == StandardLocation.MODULE_SOURCE_PATH && fo instanceof DynamicFileObject.Source )
			return new DynamicLocation.Source((DynamicFileObject.Source)fo);
		if( location == StandardLocation.CLASS_OUTPUT && fo instanceof DynamicFileObject.Source )
			return new DynamicLocation.Source((DynamicFileObject.Source)fo);
		return super.getLocationForModule(location, fo);
	}

	@Override
	public boolean contains(Location location, FileObject fo) throws IOException
	{
		if( location instanceof DynamicLocation.Plugin && fo instanceof JavaFileObject )
			return getLocationForModule(location, (JavaFileObject) fo) != null;
	    return super.contains(location, fo);
	}
	
	@Override
	public String inferModuleName(Location location) throws IOException
	{
		if(location instanceof DynamicLocation.Plugin )
			return location.getName();
		if( location instanceof DynamicLocation.Source )
			return currentModuleName;
	    return super.inferModuleName(location);
	}
	
	@Override
	public Iterable<Set<Location>> listLocationsForModules(Location location) throws IOException
	{
		if( location == StandardLocation.MODULE_PATH )
		{
			List<Set<Location>> locations = new ArrayList<>();
			for( Set<Location> l : fileManager.listLocationsForModules(location) )
				locations.add(l);
			Set<Location> pl = new HashSet<Location>();
			for( Plugin p : Plugin.all() )
			{
				Location ml = getLocationForModule(location, p.name());
				if( ml != null )
					pl.add(ml);
			}
			if( pl.size() > 0 )
				locations.add(pl);
			
			return locations;
		}
		return fileManager.listLocationsForModules(location);
    }
	
	@Override
	public Iterable<JavaFileObject> list(Location location, String packageName, Set<JavaFileObject.Kind> kinds, boolean recurse) throws IOException
	{
		if( location instanceof DynamicLocation.Plugin && kinds.contains(JavaFileObject.Kind.CLASS) )
		{
			Optional<ModuleReference> mr = pluginReference(location.getName());
			List<String> classes = mr.isPresent() ? pluginClasses(mr.get()) : null;

			if( classes != null )
			{
				String root = packageName.replace('.', '/');
				List<JavaFileObject> list = new ArrayList<>();

				for( String name : classes )
				{
					// entries outside any package are never part of a package listing
					int slash = name.lastIndexOf('/');
					if( slash < 0 ) continue;

					String dir = name.substring(0, slash);
					if( !dir.equals(root) && !(recurse && (root.isEmpty() || dir.startsWith(root + "/"))) ) continue;

					try { list.add(new DynamicFileObject.Plugin(mr.get(), name)); }
					catch(Exception e) { /* ignore */ }
				}

				if( !list.isEmpty() ) return list;
			}
		}
		
		return super.list(location, packageName, kinds, recurse);
	}
	
	@Override
	public String inferBinaryName(Location location, JavaFileObject file)
	{
		if( file instanceof DynamicFileObject.Plugin )
			return ((DynamicFileObject.Plugin) file).binaryName();
		else 
			return fileManager.inferBinaryName(location, file);
	}
	
	@Override
	public boolean hasLocation(Location location)
	{
		if( location instanceof DynamicLocation.Plugin ) return true;
		if( location instanceof DynamicLocation.Source ) return true;
		if( location instanceof DynamicLocation.Output ) return true;
		if( location == StandardLocation.CLASS_OUTPUT ) return true;
		if( location == StandardLocation.MODULE_SOURCE_PATH ) return true;
		
		return fileManager.hasLocation(location);
	}
	
	@Override
	public ClassLoader getClassLoader(final Location location)
	{
		return currentClassLoader;
	}
	
	@Override
	public JavaFileObject getJavaFileForOutput(final Location location, final String className, final JavaFileObject.Kind kind, final FileObject sibling) throws IOException
	{
		return currentClassLoader.add(new DynamicFileObject.Output(className));
	}
	
	@Override
	public JavaFileObject getJavaFileForInput(Location location, String className, Kind kind) throws IOException
	{
		if( location instanceof DynamicLocation.Source )
		{
			if( location.getName().equals("/" + className + kind.extension) )
				return ((DynamicLocation.Source)location).source();
			else
				return null;
		}
		
		if( location instanceof DynamicLocation.Plugin )
		{
			return new DynamicFileObject.Plugin(pluginReference(((DynamicLocation.Plugin)location).getName()).get(), className);
		}
		
		return super.getJavaFileForInput(location, className, kind);
	}
	
	@Override
	public boolean isSameFile(FileObject a, FileObject b)
	{
		return a != null && b != null && (a.equals(b) || super.isSameFile(a, b));
	}
}