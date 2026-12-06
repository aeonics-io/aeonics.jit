package aeonics.jit.endpoint;

import aeonics.data.Data;
import aeonics.entity.Entity;
import aeonics.entity.Registry;
import aeonics.http.Endpoint;
import aeonics.http.Endpoint.Rest;
import aeonics.http.HttpException;
import aeonics.jit.Compiler.CodeException;
import aeonics.jit.Compiler.CompileException;
import aeonics.jit.policy.Policy;
import aeonics.jit.Dynamic;
import aeonics.manager.Logger;
import aeonics.manager.Manager;
import aeonics.manager.Security;
import aeonics.template.Factory;
import aeonics.template.Parameter;

@SuppressWarnings("unused")
public class Endpoints
{
	private Endpoints() { /* no instances */ }
	
	private static final String ROOT = "/api/admin/jit/";
	
	public static void register()
	{
		// calling this method will force initialization of all private static members
		// all endpoints will be added to the registry automatically
	}
	
	private static final Endpoint.Rest.Type list = new Endpoint.Rest() { }
		.template()
		.returns("A list of dynamic entities repesentation.")
		.summary("Search dynamic entities by category")
		.description("Returns the list of dynamic elemnts that have a generated entity part of the specified category.")
		.add(new Parameter("category")
			.summary("Category")
			.description("The related entity category")
			.format(Parameter.Format.TEXT))
		.create()
		.<Rest.Type>cast()
		.process((params) -> {
			Data list = Data.list();
			for( Dynamic.Type d : Registry.of(Dynamic.class) )
				if( params.asString("category").equals(d.relatedCategory()) )
					list.add(d.export());
			return list;
		})
		.url(ROOT + "{category}")
		.method("GET")
		;
	
	private static final Endpoint.Rest.Type dynamic = new Endpoint.Rest() { }
		.template()
		.returns("In case the compilation is successful, the response contains the id of the new dynamic entity, the genetated entity category, and the generated entity id. "
				+ "In case of error, a 422 status code is returned with the error property set to the compilation error details, "
				+ "a 400 when the submitted code fails when loaded, initialised or instantiated, with the root failure, "
				+ "and a 500 when the compilation cannot run.")
		.summary("Create a new entity from source code")
		.description("This endpoint compiles the provided source code and registers the entity instance in the registry."
			+ "The endpoint returns the newly created entity id and category.")
		.add(new Parameter("code").optional(false).min(1).max(512000)
			.summary("The source code")
			.description("The source code declares exactly one public concrete top level class implementing Supplier<Entity> with a public constructor without arguments, "
				+ "next to any other class; it has no package declaration.")
			.format(Parameter.Format.CODE)
			)
		.add(new Parameter("id").optional(true).rule(Parameter.Rule.ID)
			.summary("Dynamic entity id")
			.description("If provided, this parameter specifies the existing dynamic entity to update.")
			.format(Parameter.Format.TEXT)
			.rule(Parameter.Rule.ID)
			)
		.add(new Parameter("policy").optional(true).rule(Parameter.Rule.ID)
			.summary("Compilation policy id")
			.description("If provided, the referenced policy inspects the classes used by the compiled code and may reject the compilation.")
			.format(Parameter.Format.TEXT)
			.rule(Parameter.Rule.ID)
			)
		.create()
		.<Rest.Type>cast()
		.process((parameters, user) ->
		{
			boolean isNewDynamicEntity = true;
			Dynamic.Type instance = null;
			
			try
			{
				Data entityData = Data.map().put("parameters", Data.map().put("code", parameters.get("code")));
				if( !parameters.isEmpty("policy") )
				{
					if( Registry.of(Policy.class).get(parameters.asString("policy")) == null )
						throw new HttpException(422, "Unknown compilation policy");
					entityData.put("relationships", Data.map().put("policy", Data.list().add(Data.map().put("id", parameters.asString("policy")))));
				}

				if( !parameters.isEmpty("id") )
				{
					instance = Registry.of(Dynamic.class).get(parameters.asString("id"));
					if( instance == null ) throw new HttpException(422, "Invalid dynamic entity id to update");
					isNewDynamicEntity = false;
				}
				// a new entity is compiled when created: nobody else updates it before this answer returns its id
				else
					instance = Factory.of(Dynamic.class).get(Dynamic.class).create(entityData);
				
				// the compilation of an update and the reading of its outcome are one step: a concurrent update of the
				// same entity waits, so that each request answers the outcome of its own code
				final Dynamic.Type target = instance;
				synchronized(target)
				{
					if( !isNewDynamicEntity ) Factory.update(target, entityData);
					
					// a failure throws: a new entity is removed by the catch below
					Data error = target.error();
					if( error != null )
					{
						if( error.isList() ) throw new HttpException(422, diagnostic(error.get(0)));
						else throw new HttpException(422, Data.map().put("error", error));
					}
					
					Entity entity = target.entity();
					if( entity == null )
					{
						throw new HttpException(422, Data.map().put("error", Data.list(Data.list("ERROR", 0, 0, "The code did not return a valid entity"))));
					}
					
					Manager.of(Logger.class).audit(Security.class, "Dynamic code {} compiled by {} into {} {}", target.id(), user.name(), entity.category(), entity.id());
					return Data.map()
						.put("id", target.id())
						.put("entity_category", entity.category())
						.put("entity_id", entity.id());
				}
			}
			// an Error is classified too: one from the submitted code is a failure of the code, any other a server fault
			catch(Throwable t)
			{
				// a 4xx answer or a failure of the submitted code refuses it, anything else is a failure of the platform
				boolean refused = t instanceof HttpException ? ((HttpException) t).code >= 400 && ((HttpException) t).code < 500 : causedBy(t, CodeException.class);
				Manager.of(Logger.class).audit(Security.class, "Dynamic code {} by {} {}: {}", instance == null ? parameters.asString("id") : instance.id(), user.name(),
					refused ? "refused" : "failed", t instanceof HttpException ? ((HttpException) t).code : t.getClass().getSimpleName());
				
				// in case it is a new entity, delete it if it failed
				if( isNewDynamicEntity && instance != null )
					Registry.of(Dynamic.class).remove(instance.id());
				
				// an HTTP error is an answer chosen by this endpoint or by the policy inspector; one thrown by the
				// submitted code arrives as a failure of the code instead, so the code never picks the status
				if( t instanceof HttpException )
				{
					// the caught exception is never changed: a reshaped body goes in a new one, whose message follows it
					HttpException he = (HttpException) t;
					if( he.data != null && he.data.isList() ) throw new HttpException(he.code, diagnostic(he.data.get(0)));
					if( he.data == null || !he.data.containsKey("error") ) throw new HttpException(he.code, Data.map().put("error", he.data));
					throw he;
				}
				
				// a failure of the platform (no compiler, a factory failure, an Error while compiling) is a server
				// fault: the client gets the generic 500, the cause stays in the logs
				if( !causedBy(t, CodeException.class) )
				{
					HttpException failed = new HttpException(500);
					failed.initCause(t);
					throw failed;
				}
				
				// the submitted code could not be loaded or instantiated: its author is the client, tell what failed
				// (the root cause, without the stack trace, which stays in the logs); a cause chain may loop, the depth is bounded
				Throwable root = t;
				for( int depth = 0; root.getCause() != null && depth < 32; depth++ ) root = root.getCause();
				String name = root.getClass().getSimpleName().isEmpty() ? root.getClass().getName() : root.getClass().getSimpleName();
				HttpException failed = new HttpException(400, name + (root.getMessage() == null ? "" : ": " + root.getMessage()));
				failed.initCause(t);
				throw failed;
			}
		})
		.url(ROOT + "entity")
		.method("POST")
		;
	
	/**
	 * Builds the error body of a compiler diagnostic.
	 * @param diagnostic the diagnostic: kind, line, column and message
	 * @return the error body
	 */
	private static Data diagnostic(Data diagnostic)
	{
		return Data.map().put("error", Data.map()
			.put("code", 422)
			.put("message", "Error at line " + diagnostic.get(1) + ": " + diagnostic.asString(3))
			.put("line", diagnostic.get(1)));
	}
	
	/**
	 * Tells whether a failure, or one of its causes, is of the given type. A cause chain may loop, the depth is bounded.
	 * @param t the failure
	 * @param type the type to find
	 * @return true if the failure or one of its causes is of that type
	 */
	private static boolean causedBy(Throwable t, Class<? extends Throwable> type)
	{
		for( int depth = 0; t != null && depth < 32; depth++, t = t.getCause() )
			if( type.isInstance(t) ) return true;
		return false;
	}
}
