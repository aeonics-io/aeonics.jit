package aeonics.jit.endpoint;

import aeonics.data.Data;
import aeonics.entity.Entity;
import aeonics.entity.Registry;
import aeonics.http.Endpoint;
import aeonics.http.Endpoint.Rest;
import aeonics.http.HttpException;
import aeonics.jit.Compiler.CompileException;
import aeonics.jit.policy.Policy;
import aeonics.jit.Dynamic;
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
				+ "In case of error, a 422 status code is returned with the error property set to the compilation error details.")
		.summary("Create a new entity from source code")
		.description("This endpoint compiles the provided source code and registers the entity instance in the registry."
			+ "The endpoint returns the newly created entity id and category.")
		.add(new Parameter("code").optional(false).min(1).max(512000)
			.summary("The source code")
			.description("The source code must implement the Supplier<Entity> interface.")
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
		.process((parameters) ->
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
					Factory.update(instance, entityData);
					isNewDynamicEntity = false;
				}
				else
					instance = Factory.of(Dynamic.class).get(Dynamic.class).create(entityData);
				
				Data error = instance.error();
				if( error != null )
				{
					// in case it is a new entity, delete it if it failed
					if( isNewDynamicEntity && instance != null )
						Registry.of(Dynamic.class).remove(instance.id());
					if( error.isList() )
					{
						error = error.get(0);
						throw new HttpException(422, Data.map().put("error", Data.map()
							.put("code", 422)
							.put("message", "Error at line " + error.get(1) + ": " + error.asString(3))
							.put("line", error.get(1))
						));
					}
					else throw new HttpException(422, Data.map().put("error", error));
				}
				
				Entity entity = instance.entity();
				if( entity == null )
				{
					// in case it is a new entity, delete it if it failed
					if( isNewDynamicEntity && instance != null )
						Registry.of(Dynamic.class).remove(instance.id());
					throw new HttpException(422, Data.map().put("error", Data.list(Data.list("ERROR", 0, 0, "The code did not return a valid entity"))));
				}
				
				return Data.map()
					.put("id", instance.id())
					.put("entity_category", entity.category())
					.put("entity_id", entity.id());
			}
			// an Error from the submitted code (a failing static initializer, a missing class) is answered as any other failure
			catch(Throwable t)
			{
				// in case it is a new entity, delete it if it failed
				if( isNewDynamicEntity && instance != null )
					Registry.of(Dynamic.class).remove(instance.id());
				
				Throwable e = t.getCause() instanceof HttpException ? t.getCause() : t;
				if( e instanceof HttpException )
				{
					Data data = ((HttpException)e).data;
					if( data != null && data.isList() )
					{
						data = data.get(0);
						((HttpException)e).data = Data.map().put("error", Data.map()
							.put("code", 422)
							.put("message", "Error at line " + data.get(1) + ": " + data.asString(3))
							.put("line", data.get(1))
						);
					}
					else if( data == null || !data.containsKey("error") )
						((HttpException)e).data = Data.map().put("error", data);
					throw (HttpException) e;
				}
				
				// the submitted code could not be compiled or instantiated: its author is the client, tell what failed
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
}
