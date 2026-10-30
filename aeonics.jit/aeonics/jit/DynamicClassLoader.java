package aeonics.jit;

import java.util.HashMap;
import java.util.Map;

import aeonics.Plugin;

class DynamicClassLoader extends ClassLoader
{
	Map<String, DynamicFileObject.Output> classes = new HashMap<>();
	
	public DynamicFileObject.Output add(DynamicFileObject.Output file)
	{
		String name = file.getName().replace('/', '.');
		name = name.substring(1, name.length()-6);
		classes.put(name, file);
		return file;
	}
	
	public DynamicClassLoader(String moduleName)
	{
		super(moduleName, Plugin.class.getClassLoader());
	}
	
	protected Class<?> findClass(String name) throws ClassNotFoundException 
	{
		Class<?> existing = findLoadedClass(name);
		if( existing != null ) return existing;
		
		if( classes.containsKey(name) )
		{
			final byte[] b = classes.get(name).bytecode.toByteArray();
			existing = super.defineClass(name, b, 0, b.length);
			
			return existing;
		}
		
        return super.findClass(name);
    }
	
	protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException
	{
		// the boot layer (JDK and aeonics.boot) through the parent, then the compiled classes
		try { return super.loadClass(name, resolve); }
		catch (ClassNotFoundException e) { /* ignore */ }

		// then only the module that holds the class: asking other modules hands the class back to the
		// shared plugin class loader, and two threads doing so in opposite order deadlock
		ClassLoader loader = Plugin.loaderOf(name);
		if( loader == null ) throw new ClassNotFoundException(name);
		return loader.loadClass(name);
	}
}
