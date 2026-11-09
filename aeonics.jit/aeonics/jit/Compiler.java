package aeonics.jit;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.Writer;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.StringJoiner;

import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaCompiler.CompilationTask;
import javax.tools.JavaFileObject;
import javax.tools.ToolProvider;

import aeonics.Plugin;
import aeonics.data.Data;
import aeonics.http.HttpException;
import aeonics.jit.policy.References;
import aeonics.manager.Logger;
import aeonics.manager.Manager;
import aeonics.util.Functions.Consumer;
import aeonics.util.Tuples.Tuple;

public class Compiler
{
	public static class CompileException extends RuntimeException
	{
		public Data data;
		public CompileException(Data d) { data = d; }
		public String toString() { return data.toString(); }
	}
	
	/**
	 * A failure of the submitted code itself, as opposed to a failure of the platform: the inspector
	 * rejected it with an exception that is not an HTTP error, its class failed to load, initialise or
	 * instantiate, or it is not a supplier of entity or its supplier failed. The cause is what the code
	 * or the inspector threw, an {@link Error} included, except a {@link VirtualMachineError} (out of
	 * memory, stack overflow), which is a failure of the platform and is thrown as is.
	 */
	public static class CodeException extends RuntimeException
	{
		public CodeException(Throwable cause) { super(cause); }
	}
	
	private static String generateUniqueModuleName()
	{
		long now = System.nanoTime();
		if( now < 0 ) now *= -1;
		return "_m_" + now + "_";
	}
	
	private static Writer getLogWriter()
	{
		return new Writer()
		{
			ByteArrayOutputStream data = new ByteArrayOutputStream();
			public void write(char[] cbuf, int off, int len) throws IOException { data.write(new String(cbuf, off, len).getBytes()); }
			public synchronized void flush() throws IOException { if( data.size() == 0 ) return; System.out.println(data.toString()); data.reset(); }
			public void close() throws IOException { flush(); }
		};
	}
	
	private static String getModuleInfo(String moduleName)
	{
		String moduleInfo = "module " + moduleName + " { ";
		for(Plugin p : Plugin.all()) 
			moduleInfo += "requires " + p.name() + "; ";
		moduleInfo += "}";
		
		return moduleInfo;
	}
	
	private static List<String> getCompilerOptions(String module)
	{
		List<String> options = new ArrayList<>();
		// we need to specify the module name here to force the compiler to compile as a module
		options.add("--module"); options.add(module);
		// we need to specify the output directory even though we do not use it
		options.add("-d"); options.add("X");
		// we need to specify the module source directory even though we do not use it
		options.add("--module-source-path"); options.add("X");
		// we need to include all modules so that the compiler is aware of them
		options.add("--add-modules");
		StringJoiner j = new StringJoiner(",");
		for(Plugin p : Plugin.all())
			j.add(p.name());
		options.add(j.toString());
		
		return options;
	}
	
	/**
	 * Compiles the given code and hands the caller the members and interfaces the resulting bytecode
	 * references, before any class is loaded or instantiated. Throwing from the inspector aborts the
	 * whole compilation and nothing is loaded or run.
	 * <p>
	 * The code is compiled as it is, without guessing a class name from the text: the entry class is
	 * chosen among the compiled classes once javac is done. It is the one public concrete top level class of
	 * the expected type with a public constructor without arguments. Nested, local and anonymous
	 * classes, records, enums and any other class may sit next to it. A {@code package} declaration is
	 * not allowed: the code is compiled in its own generated package.
	 * @param <T> the compiled instance type
	 * @param code the source code to compile
	 * @param type the type the entry class implements or extends
	 * @param inspector receives the references and may throw to reject the code, or null to skip inspection
	 * @return the instance of the entry class and its generated module name
	 * @throws CompileException if the code does not compile, or declares no entry class or several
	 * @throws CodeException if the inspector rejects the code, or the entry class fails to load, initialise or instantiate
	 * @throws Exception if the compilation cannot run
	 */
	public static <T> Tuple<T, String> compile(String code, Class<T> type, Consumer<References> inspector) throws Exception
	{
		return compile(code, type, aeonics.Plugin.class.getClassLoader(), inspector);
	}

	@SuppressWarnings("unchecked")
	private static <T> Tuple<T, String> compile(String code, Class<T> type, ClassLoader context, Consumer<References> inspector) throws Exception
	{
		JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
		if( javac == null )
		{
			Manager.of(Logger.class).warning(Dynamic.class, "Compilation is not possible: no Java compiler available");
			throw new IllegalStateException("No Java compiler available");
		}
		
		String module = generateUniqueModuleName();
		DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<JavaFileObject>();
		VolatileFileManager fileManager = new VolatileFileManager(module, javac.getStandardFileManager(null, null, null));

		try
		{
			CompilationTask task = javac.getTask(
				getLogWriter(),
				fileManager,
				diagnostics,
				getCompilerOptions(module),
				null,
				Arrays.asList(
					new DynamicFileObject.Source("module-info", getModuleInfo(module)),
					// a fixed name whatever class the code declares, public ones included: the source is compatible with any name
					new DynamicFileObject.Source(module + ".Source", "package " + module + "; " + code)
					)
				);

			if( task.call() )
			{
				// hand the references of every compiled class to the inspector before anything is loaded
				if( inspector != null )
				{
					Set<String> invoked = new HashSet<>();
					Set<String> interfaces = new HashSet<>();
					DynamicClassLoader loader = (DynamicClassLoader) fileManager.getClassLoader(null);
					for( DynamicFileObject.Output o : loader.classes.values() )
						scan(o.bytecode.toByteArray(), invoked, interfaces);
					// an HTTP error of the inspector carries the answer it chose, anything else rejects the code
					try { inspector.accept(new References(module, invoked, interfaces)); }
					catch(HttpException | VirtualMachineError e) { throw e; }
					catch(Throwable t) { throw new CodeException(t); }
				}

				Class<?> entry = entry((DynamicClassLoader) fileManager.getClassLoader(null), type);
				try
				{
					// the static initializer of the entry class runs here, not when it was chosen
					T instance = (T) entry.getConstructor().newInstance();
					return Tuple.of(instance, module);
				}
				// anything the submitted code throws while initialised or instantiated, an Error included
				catch(VirtualMachineError vme)
				{
					throw vme;
				}
				catch(Throwable t)
				{
					throw new CodeException(t);
				}
			}
			else
			{
				Data error = Data.list();
				for( Diagnostic<?> d : diagnostics.getDiagnostics() )
					error.add(Data.list().add(d.getKind()).add(d.getLineNumber()).add(d.getColumnNumber()).add(d.getMessage(null)));
				throw new CompileException(error);
			}
		}
		finally
		{
			// the class loader keeps the bytecode in memory, so the file manager is no longer needed.
			// closing it releases the archives javac opened instead of leaving them to the GC.
			try { fileManager.close(); }
			catch(IOException e) { Manager.of(Logger.class).warning(Compiler.class, e); }
		}
	}

	/**
	 * Chooses the entry class among the compiled classes: the one public top level class of the given
	 * type, neither abstract nor an interface, with a public constructor without arguments. Loading a
	 * class to look at it does not run its static initializer.
	 * @param loader the loader holding the compiled classes
	 * @param type the type the entry class implements or extends
	 * @return the entry class
	 * @throws CompileException if no class or several classes qualify
	 * @throws CodeException if a compiled class fails to load
	 */
	private static Class<?> entry(DynamicClassLoader loader, Class<?> type)
	{
		List<Class<?>> found = new ArrayList<>();
		List<String> names = new ArrayList<>(loader.classes.keySet());
		Collections.sort(names);
		for( String name : names )
		{
			// the module declaration is compiled with the code, it is not a class
			if( name.equals("module-info") ) continue;
			Class<?> c;
			try { c = loader.loadClass(name); }
			catch(VirtualMachineError vme) { throw vme; }
			catch(Throwable t) { throw new CodeException(t); }
			
			if( c.getEnclosingClass() != null || !Modifier.isPublic(c.getModifiers()) || Modifier.isAbstract(c.getModifiers())
				|| !type.isAssignableFrom(c) ) continue;
			try { c.getConstructor(); }
			catch(NoSuchMethodException e) { continue; }
			found.add(c);
		}
		
		if( found.size() == 1 ) return found.get(0);
		
		StringJoiner listed = new StringJoiner(", ");
		for( Class<?> c : found ) listed.add(c.getSimpleName());
		throw new CompileException(Data.map().put("code", 422).put("message", found.isEmpty()
			? "The code declares no public concrete class implementing " + type.getCanonicalName() + " with a public constructor without arguments"
			: "The code declares several public classes implementing " + type.getCanonicalName() + ": " + listed));
	}

	/**
	 * Reads a compiled class and collects the members it invokes and the interfaces it implements.
	 * <p>
	 * Only these two axes are collected. The interface a lambda or a method reference implements is
	 * read from the returned type of its call site, the one descriptor type collected: the class
	 * implementing it is generated at run time, so no class of the unit declares it. Other types named
	 * in descriptors are deliberately ignored: a parameter, return or field type can only be acted
	 * upon through a call, which is reported here against its own owner. Bare class constants are
	 * ignored for the same reason, and because the {@code InnerClasses} attribute forces the enclosing
	 * class of every nested type named anywhere into the pool, which makes bare constants report types
	 * the code never touches. The compiler emits such an entry for
	 * {@code java.lang.invoke.MethodHandles} in every class holding a lambda or a string
	 * concatenation, purely to record that {@code Lookup} nests inside it.
	 * <p>
	 * The bytecode is trusted by design: it is what javac just produced in this process, never bytes
	 * from outside. It is not validated (magic number, pool indexes): code able to hand malformed
	 * bytes to this method already runs inside the instance.
	 * @param bytecode the compiled class bytes
	 * @param invoked collects the invoked members as {@code package.Class.member} in dot form
	 * @param interfaces collects the implemented interface names in dot form, those implemented by a lambda or a
	 * method reference included
	 * @throws IOException if the bytecode cannot be read
	 */
	private static void scan(byte[] bytecode, Set<String> invoked, Set<String> interfaces) throws IOException
	{
		DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytecode));
		in.readInt();           // 0xCAFEBABE magic
		in.readUnsignedShort(); // minor version
		in.readUnsignedShort(); // major version
		int count = in.readUnsignedShort();
		String[] utf8 = new String[count];
		int[] classNameIndex = new int[count];
		int[] refClassIndex = new int[count];
		int[] refNameAndTypeIndex = new int[count];
		int[] nameIndex = new int[count];
		int[] descriptorIndex = new int[count];
		int[] handleIndex = new int[count];
		int[] bootstrapIndex = new int[count];
		int[] callSiteIndex = new int[count];
		int[] integer = new int[count];
		for( int i = 1; i < count; i++ )
		{
			int tag = in.readUnsignedByte();
			switch( tag )
			{
				case 1:  utf8[i] = in.readUTF(); break;                                              // Utf8
				case 7:  classNameIndex[i] = in.readUnsignedShort(); break;                          // Class -> name
				case 12: nameIndex[i] = in.readUnsignedShort(); descriptorIndex[i] = in.readUnsignedShort(); break; // NameAndType -> name, descriptor
				case 9: case 10: case 11:                                                            // Field/Method/InterfaceMethodref -> class, name and type
					refClassIndex[i] = in.readUnsignedShort();
					refNameAndTypeIndex[i] = in.readUnsignedShort(); break;
				case 8: case 16: case 19: case 20: in.readUnsignedShort(); break;                    // String, MethodType, Module, Package
				case 15: in.readUnsignedByte(); handleIndex[i] = in.readUnsignedShort(); break;      // MethodHandle -> Field/Method/InterfaceMethodref
				case 18: bootstrapIndex[i] = in.readUnsignedShort(); callSiteIndex[i] = in.readUnsignedShort(); break; // InvokeDynamic -> bootstrap, name and type
				case 3:  integer[i] = in.readInt(); break;                                            // Integer
				case 4: case 17: in.readInt(); break;                                                // Float, Dynamic
				case 5: case 6: in.readLong(); i++; break;                                           // Long, Double occupy two pool slots
				default: throw new IOException("Unexpected constant pool tag " + tag);
			}
		}

		// a MethodHandle constant points back at a Field/Method/InterfaceMethodref, so lambda bodies,
		// method references and the bootstrap methods behind lambdas and string concatenation are all
		// already covered by the references collected above
		for( int i = 1; i < count; i++ )
		{
			if( refClassIndex[i] == 0 ) continue;
			String type = utf8[classNameIndex[refClassIndex[i]]];
			String member = utf8[nameIndex[refNameAndTypeIndex[i]]];
			if( type == null || member == null ) continue;
			invoked.add(owner(type) + "." + member);
		}

		in.readUnsignedShort(); // access flags
		in.readUnsignedShort(); // this class
		in.readUnsignedShort(); // super class, already covered by the constructor it is chained to
		int n = in.readUnsignedShort();
		for( int i = 0; i < n; i++ )
		{
			String name = utf8[classNameIndex[in.readUnsignedShort()]];
			if( name != null ) interfaces.add(owner(name));
		}

		// a lambda or a method reference implements its functional interface without the class declaring it:
		// the interface is the type its call site returns, and the bootstrap method tells such a call site apart
		// from the others (string concatenation, records); the bootstrap methods are a class attribute
		skipMembers(in); // fields
		skipMembers(in); // methods
		int[][] bootstraps = new int[0][];
		n = in.readUnsignedShort();
		for( int i = 0; i < n; i++ )
		{
			String name = utf8[in.readUnsignedShort()];
			int length = in.readInt();
			if( !"BootstrapMethods".equals(name) ) { in.readFully(new byte[length]); continue; }
			bootstraps = new int[in.readUnsignedShort()][];
			for( int b = 0; b < bootstraps.length; b++ )
			{
				int handle = in.readUnsignedShort();
				int[] bootstrap = new int[in.readUnsignedShort() + 1];
				bootstrap[0] = handle;
				for( int a = 1; a < bootstrap.length; a++ ) bootstrap[a] = in.readUnsignedShort();
				bootstraps[b] = bootstrap;
			}
		}

		for( int i = 1; i < count; i++ )
		{
			if( callSiteIndex[i] == 0 || bootstrapIndex[i] >= bootstraps.length ) continue;
			int[] bootstrap = bootstraps[bootstrapIndex[i]];
			int method = handleIndex[bootstrap[0]];
			if( !"java/lang/invoke/LambdaMetafactory".equals(utf8[classNameIndex[refClassIndex[method]]]) ) continue;

			// the returned type of the call site descriptor: "(captured arguments)Lthe/Interface;"
			String descriptor = utf8[descriptorIndex[callSiteIndex[i]]];
			int close = descriptor.lastIndexOf(')');
			if( close >= 0 && descriptor.charAt(close + 1) == 'L' && descriptor.endsWith(";") )
				interfaces.add(owner(descriptor.substring(close + 2, descriptor.length() - 1)));

			// altMetafactory: arguments 1 to 3 are the method types and the implementation, then the flags,
			// serializable (1) adds java.io.Serializable, markers (2) are followed by their count and classes
			if( "altMetafactory".equals(utf8[nameIndex[refNameAndTypeIndex[method]]]) && bootstrap.length > 4 )
			{
				int flags = integer[bootstrap[4]];
				if( (flags & 1) != 0 ) interfaces.add("java.io.Serializable");
				if( (flags & 2) != 0 && bootstrap.length > 5 )
				{
					int markers = integer[bootstrap[5]];
					for( int m = 0; m < markers && 6 + m < bootstrap.length; m++ )
					{
						String marker = utf8[classNameIndex[bootstrap[6 + m]]];
						if( marker != null ) interfaces.add(owner(marker));
					}
				}
			}
		}
	}

	/**
	 * Reads past the fields or the methods of a class, with their attributes.
	 * @param in the class bytes, positioned on the member count
	 * @throws IOException if the bytecode cannot be read
	 */
	private static void skipMembers(DataInputStream in) throws IOException
	{
		int members = in.readUnsignedShort();
		for( int i = 0; i < members; i++ )
		{
			in.readUnsignedShort(); // access flags
			in.readUnsignedShort(); // name
			in.readUnsignedShort(); // descriptor
			int attributes = in.readUnsignedShort();
			for( int a = 0; a < attributes; a++ )
			{
				in.readUnsignedShort(); // name
				in.readFully(new byte[in.readInt()]);
			}
		}
	}

	/**
	 * Converts an owner name in internal {@code java/lang/Foo} form to dot form. An array owner is
	 * reduced to its element type, and a primitive array to {@link Object} since it declares no
	 * member of its own.
	 * @param name the internal owner name
	 * @return the owner name in dot form
	 */
	private static String owner(String name)
	{
		int dims = 0;
		while( dims < name.length() && name.charAt(dims) == '[' ) dims++;
		if( dims == 0 ) return name.replace('/', '.');
		if( dims < name.length() && name.charAt(dims) == 'L' && name.endsWith(";") )
			return name.substring(dims + 1, name.length() - 1).replace('/', '.');
		return "java.lang.Object";
	}
}
